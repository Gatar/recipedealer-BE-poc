package com.gatar.recipedealer.auth;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.household.HouseholdProperties;
import com.gatar.recipedealer.household.HouseholdService;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.Mailer;
import com.gatar.recipedealer.web.ApiException;

/**
 * Deleting a household from the website (Google Play: account deletion outside the app; docs/accounts-simplification.md
 * §8). The form takes an address; if it is a login of a household's owner, a link {@code /delete#token} (1 h, single
 * use, only its SHA-256 stored) goes to it. The answer is the same whether a mail went out or not. Opening the link
 * deletes nothing: the page shows the household ({@link #preview}) and deletes it on a button ({@link #confirm}), with
 * the restore period like any deletion. The token travels in the URL fragment and the POST body, never in a log.
 */
@Service
public class DeletionLinks {

    static final String RATE_KEY = "deletion";
    private static final Logger log = LoggerFactory.getLogger(DeletionLinks.class);
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d.MM.yyyy HH:mm")
            .withZone(ZoneId.of("Europe/Warsaw"));

    private final JdbcClient jdbc;
    private final HouseholdService households;
    private final HouseholdProperties properties;
    private final AuthProperties auth;
    private final Mailer mailer;
    private final LoginRateLimiter rateLimiter;
    private final SecureRandom random = new SecureRandom();
    private final SlidingWindows perAddress;
    private final SlidingWindows perClient;

    public DeletionLinks(JdbcClient jdbc, HouseholdService households, HouseholdProperties properties,
                         AuthProperties auth, Mailer mailer, LoginRateLimiter rateLimiter) {
        this.jdbc = jdbc;
        this.households = households;
        this.properties = properties;
        this.auth = auth;
        this.mailer = mailer;
        this.rateLimiter = rateLimiter;
        this.perAddress = new SlidingWindows(Duration.ofHours(1), 10_000, Clock.systemUTC());
        this.perClient = new SlidingWindows(Duration.ofHours(1), 10_000, Clock.systemUTC());
    }

    /** What a link deletes: the household's name, its own recipes and how long it could be restored after. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Preview(String householdName, int recipes, int restoreDays) {
    }

    /** {@code restorableUntil}: null when the household was empty and is deleted for good at once. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Deleted(Instant restorableUntil) {
    }

    /**
     * Mails a deletion link to the address if it is a live login of a household's owner (never for the default
     * household). 429 {@code too_many_requests} past 10 requests per client address within an hour; past 3 mails per
     * address within an hour nothing is sent, silently.
     */
    @Transactional
    public void start(String email) {
        String address = EmailAddresses.checked(email);
        String key = EmailAddresses.key(address);
        String client = LoginRateLimiter.clientAddress();
        if (client != null && !LoginRateLimiter.loopback(client) && !perClient.tryAdd(client, 10)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", "too many requests, try later");
        }
        record Login(UUID householdId, String email, String name) {
        }
        var login = jdbc.sql("""
                        SELECT l.household_id, l.email, h.name FROM login_identity l JOIN household h ON h.id = l.household_id
                        WHERE l.email_key = :key AND l.retired_at IS NULL AND h.deleted_at IS NULL AND h.id <> :default
                        ORDER BY l.role DESC LIMIT 1""")
                .param("key", key).param("default", Households.DEFAULT_ID)
                .query((rs, n) -> new Login(Jdbc.uuid(rs, "household_id"), rs.getString("email"), rs.getString("name")))
                .optional();
        if (login.isEmpty() || !perAddress.tryAdd(key, 3)) {
            return;
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant until = jdbc.sql("""
                        INSERT INTO household_deletion_link (id, token_hash, household_id, expires_at)
                        VALUES (:id, :hash, :household, now() + make_interval(secs => :ttl)) RETURNING expires_at""")
                .param("id", Ids.newId()).param("hash", Hashing.sha256(token))
                .param("household", login.get().householdId())
                .param("ttl", (double) properties.deletionLinkTtl().toSeconds())
                .query((rs, n) -> Jdbc.instant(rs, "expires_at")).single();
        mailer.send(new Mail(login.get().email(), "Usunięcie domu w RecipeDealer", """
                Ktoś poprosił na stronie RecipeDealer o usunięcie domu „%s”, do którego należy ten adres.

                Żeby usunąć dom, otwórz ten link do %s i potwierdź na stronie:
                %s

                Samo otwarcie linku niczego nie usuwa. Po usunięciu możesz przywrócić dom przez %d dni (zaloguj się
                w aplikacji i wybierz „Przywróć dom”), potem usuniemy go na stałe.
                Jeśli to nie Ty, zignoruj tę wiadomość.
                """.formatted(login.get().name(), WHEN.format(until), auth.publicUrl() + "/delete#" + token,
                properties.restoreDays())));
    }

    /** What the link deletes, without using it up. 403 {@code invalid_deletion_link} (counted as a failed attempt). */
    @Transactional(readOnly = true)
    public Preview preview(String token) {
        rateLimiter.check(RATE_KEY);
        UUID householdId = live(token, false);
        int recipes = jdbc.sql("""
                        SELECT count(*) FROM recipe WHERE household_id = :id AND deleted_at IS NULL
                          AND merged_into IS NULL AND sample_pack IS NULL""")
                .param("id", householdId).query(Integer.class).single();
        String name = jdbc.sql("SELECT name FROM household WHERE id = :id").param("id", householdId)
                .query(String.class).single();
        return new Preview(name, recipes, properties.restoreDays());
    }

    /** Uses the link up and deletes its household. 403 {@code invalid_deletion_link}. */
    @Transactional
    public Deleted confirm(String token) {
        rateLimiter.check(RATE_KEY);
        UUID householdId = live(token, true);
        Instant until = households.deleteHousehold(householdId, "przez link ze strony recipedealer.com");
        log.info("Household {} deleted through the website's link", householdId);
        return new Deleted(until);
    }

    private UUID live(String token, boolean useUp) {
        String sql = useUp ? """
                UPDATE household_deletion_link l SET used_at = now()
                FROM household h
                WHERE h.id = l.household_id AND l.token_hash = :hash AND l.used_at IS NULL AND l.expires_at > now()
                  AND h.deleted_at IS NULL
                RETURNING l.household_id""" : """
                SELECT l.household_id FROM household_deletion_link l JOIN household h ON h.id = l.household_id
                WHERE l.token_hash = :hash AND l.used_at IS NULL AND l.expires_at > now() AND h.deleted_at IS NULL""";
        return jdbc.sql(sql).param("hash", Hashing.sha256(token == null ? "" : token.strip()))
                .query(UUID.class).optional().orElseThrow(() -> {
                    rateLimiter.failure(RATE_KEY);
                    return new ApiException(HttpStatus.FORBIDDEN, "invalid_deletion_link",
                            "this link expired, was used or is wrong");
                });
    }
}
