package com.gatar.recipedealer.auth;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.Mailer;
import com.gatar.recipedealer.plan.Alarms;
import com.gatar.recipedealer.web.ApiException;

/**
 * Logins by a one-time e-mail code (§4): 6 digits, 15 minutes, 5 attempts per code, at most two valid codes per
 * address (a third voids the oldest). The answer to "send a code" never tells whether the address has a household.
 * Limits, in memory: per address 5 mails an hour and 10 a day, 15 wrong codes a day (then every code of the address
 * is void until fewer than 15 are left in the last 24 h); per client address and per network (IPv4 /24, IPv6 /48) on
 * mails; wrong codes also count in {@link LoginRateLimiter}. No global lock: unusual totals only raise an alarm.
 * The Google Play reviewers' address ({@link AuthProperties#reviewEmail()}) gets no mail and no stored code: while the
 * admin switch is on, its fixed code works (same wrong-code limits); while off, its codes are wrong like any other.
 */
@Component
public class EmailCodes {

    public static final List<String> PURPOSES = List.of("login", "owner_confirmation", "new_address");
    static final String RATE_KEY = "email_code";
    private static final int MAX_VALID = 2;
    private static final int KEYS = 100_000;

    private final JdbcClient jdbc;
    private final AuthProperties properties;
    private final ServerSecret secret;
    private final DomainCheck domains;
    private final Mailer mailer;
    private final Tickets tickets;
    private final ServerSettings settings;
    private final LoginRateLimiter rateLimiter;
    private final Alarms alarms;
    private final SecureRandom random = new SecureRandom();
    private final SlidingWindows mailsHour;
    private final SlidingWindows mailsDay;
    private final SlidingWindows wrongDay;
    private final SlidingWindows hourly;
    private final AtomicLong lastMailAlarm = new AtomicLong();
    private final AtomicLong lastWrongAlarm = new AtomicLong();

    public EmailCodes(JdbcClient jdbc, AuthProperties properties, ServerSecret secret, DomainCheck domains,
                      Mailer mailer, Tickets tickets, ServerSettings settings, LoginRateLimiter rateLimiter,
                      Alarms alarms) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.secret = secret;
        this.domains = domains;
        this.mailer = mailer;
        this.tickets = tickets;
        this.settings = settings;
        this.rateLimiter = rateLimiter;
        this.alarms = alarms;
        Clock clock = Clock.systemUTC();
        this.mailsHour = new SlidingWindows(Duration.ofHours(1), KEYS, clock);
        this.mailsDay = new SlidingWindows(Duration.ofHours(24), KEYS, clock);
        this.wrongDay = new SlidingWindows(Duration.ofHours(24), KEYS, clock);
        this.hourly = new SlidingWindows(Duration.ofHours(1), KEYS, clock);
    }

    /**
     * Sends a code (202 for every address whose domain accepts mail). {@code purpose} only chooses the mail's text.
     * 503 {@code email_login_disabled} (admin switch), 422 {@code email_domain_invalid} (no MX), 429.
     */
    @Transactional
    public void start(String email, String purpose) {
        if (settings.emailLoginDisabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "email_login_disabled",
                    "logging in with an e-mail code is switched off for now; use Google or a household code");
        }
        String address = EmailAddresses.checked(email);
        String purposeText = purpose == null || purpose.isBlank() ? "login" : purpose;
        if (!PURPOSES.contains(purposeText)) {
            throw ApiException.badRequest("purpose must be one of " + PURPOSES);
        }
        String key = EmailAddresses.key(address);
        if (reviewAddress(key)) {
            return;  // nothing to send: the reviewers have the fixed code from Play Console
        }
        requireAcceptingDomain(address, key);
        String client = LoginRateLimiter.clientAddress();
        if (client != null && !LoginRateLimiter.loopback(client)
                && (!hourly.tryAdd("ip:" + client, properties.mailsPerAddressHour())
                    || !hourly.tryAdd("net:" + SlidingWindows.wideNetwork(client), properties.mailsPerNetworkHour()))) {
            throw tooMany();
        }
        if (wrongDay.count(key) >= properties.wrongCodesPerDay() || mailsHour.count(key) >= properties.mailsPerHour()
                || mailsDay.count(key) >= properties.mailsPerDay()) {
            throw tooMany();
        }
        mailsHour.add(key);
        mailsDay.add(key);
        String code = "%06d".formatted(random.nextInt(1_000_000));
        jdbc.sql("""
                        UPDATE email_code SET revoked_at = now()
                        WHERE id IN (SELECT id FROM email_code
                                     WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL
                                       AND expires_at > now() AND failures < :max
                                     ORDER BY created_at DESC OFFSET :keep)""")
                .param("key", key).param("max", properties.maxCodeFailures()).param("keep", MAX_VALID - 1).update();
        jdbc.sql("""
                        INSERT INTO email_code (id, email_key, code_hash, expires_at)
                        VALUES (:id, :key, :hash, now() + make_interval(secs => :ttl))""")
                .param("id", Ids.newId()).param("key", key).param("hash", hash(key, code))
                .param("ttl", (double) properties.emailCodeTtl().toSeconds()).update();
        mailer.send(new Mail(address, subject(purposeText, code), text(purposeText, code)));
        alarmIfUnusual("mails", properties.alarmMailsPerHour(), lastMailAlarm,
                "unusually many login e-mails within an hour");
    }

    /** 422 {@code email_domain_invalid} unless the address's domain has an MX record (test domain on stage: skipped). */
    public void requireAcceptingDomain(String address, String key) {
        if (!properties.testAddress(key) && !domains.acceptsMail(EmailAddresses.domain(address))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "email_domain_invalid",
                    "the domain " + EmailAddresses.domain(address) + " does not accept mail");
        }
    }

    /** A ticket for the address if the code is one of its valid codes; 403 {@code invalid_code}, 429. */
    @Transactional(noRollbackFor = ApiException.class)
    public Tickets.TicketView verify(String email, String code) {
        String address = EmailAddresses.checked(email);
        String key = EmailAddresses.key(address);
        rateLimiter.check(RATE_KEY);
        if (wrongDay.count(key) >= properties.wrongCodesPerDay()) {
            throw tooMany();
        }
        String digits = code == null ? "" : code.replaceAll("\\s", "");
        if (reviewAddress(key)) {
            if (settings.reviewLoginEnabled() && ServerSecret.same(hash(key, digits), hash(key, properties.reviewCode().strip()))) {
                return tickets.issue(VerifiedIdentity.email(address));
            }
            return wrongCode(key);
        }
        byte[] hash = hash(key, digits);
        record Code(UUID id, byte[] hash) {
        }
        List<Code> valid = jdbc.sql("""
                        SELECT id, code_hash FROM email_code
                        WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL AND expires_at > now()
                          AND failures < :max
                        ORDER BY created_at DESC FOR UPDATE""")
                .param("key", key).param("max", properties.maxCodeFailures())
                .query((rs, n) -> new Code(Jdbc.uuid(rs, "id"), rs.getBytes("code_hash"))).list();
        for (Code c : valid) {
            if (digits.matches("\\d{6}") && ServerSecret.same(c.hash(), hash)) {
                jdbc.sql("UPDATE email_code SET used_at = now() WHERE id = :id").param("id", c.id()).update();
                jdbc.sql("UPDATE email_code SET revoked_at = now() WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL")
                        .param("key", key).update();
                return tickets.issue(VerifiedIdentity.email(address));
            }
        }
        return wrongCode(key);
    }

    /** Counts a wrong code for the address and its valid codes, then 403 {@code invalid_code}. */
    private Tickets.TicketView wrongCode(String key) {
        rateLimiter.failure(RATE_KEY);
        wrongDay.add(key);
        jdbc.sql("""
                        UPDATE email_code SET failures = failures + 1
                        WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL AND expires_at > now()""")
                .param("key", key).update();
        if (wrongDay.count(key) >= properties.wrongCodesPerDay()) {
            jdbc.sql("UPDATE email_code SET revoked_at = now() WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL")
                    .param("key", key).update();
        }
        alarmIfUnusual("wrong", properties.alarmWrongCodesPerHour(), lastWrongAlarm,
                "unusually many wrong e-mail codes within an hour");
        throw new ApiException(HttpStatus.FORBIDDEN, "invalid_code", "the code is wrong, used or expired");
    }

    /** Whether the address is the Google Play reviewers' one (configured; the switch is checked on verify). */
    private boolean reviewAddress(String key) {
        return properties.reviewConfigured() && key.equals(EmailAddresses.key(EmailAddresses.checked(properties.reviewEmail())));
    }

    /** Deletes codes that expired more than a day ago. */
    @Transactional
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM email_code WHERE expires_at < now() - interval '1 day'").update();
    }

    /** For tests. */
    public void reset() {
        mailsHour.reset();
        mailsDay.reset();
        wrongDay.reset();
        hourly.reset();
    }

    private byte[] hash(String key, String code) {
        return secret.hmac("email_code", key, code);
    }

    private void alarmIfUnusual(String counter, int threshold, AtomicLong last, String message) {
        hourly.add("global:" + counter);
        long now = System.currentTimeMillis();
        if (hourly.count("global:" + counter) >= threshold && now - last.get() > Duration.ofHours(1).toMillis()) {
            last.set(now);
            alarms.raise(Alarms.LOGIN_TRAFFIC, null, null, message + " (" + threshold + "+)");
        }
    }

    private static ApiException tooMany() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", "too many codes, try again later");
    }

    private static String subject(String purpose, String code) {
        return switch (purpose) {
            case "owner_confirmation" -> code + " – kod potwierdzenia właściciela";
            case "new_address" -> code + " – kod dodania adresu";
            default -> code + " – kod logowania do RecipeDealer";
        };
    }

    private static String text(String purpose, String code) {
        String what = switch (purpose) {
            case "owner_confirmation" -> "Twój kod do potwierdzenia, że jesteś właścicielem domu w RecipeDealer:";
            case "new_address" -> "Twój kod do dodania tego adresu do domu w RecipeDealer:";
            default -> "Twój kod logowania do RecipeDealer:";
        };
        return """
                %s

                    %s

                Kod jest ważny 15 minut. Wpisz go w aplikacji.

                Nie podawaj tego kodu nikomu. RecipeDealer nigdy o niego nie prosi.
                Jeśli to nie Ty prosisz o kod, zignoruj tę wiadomość.
                """.formatted(what, code);
    }
}
