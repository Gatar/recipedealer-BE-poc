package com.gatar.recipedealer.household;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.auth.AuthProperties;
import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.Mailer;
import com.gatar.recipedealer.web.ApiException;

/**
 * Changes of the owner's logins (§7): before each one the owner and the live logins are recorded, and the owner's
 * addresses of that moment get a mail saying what changed, when and from which device. Addresses an e-mail code logs
 * into (§1) also get the "Not me" link (7 days, token in the URL fragment, confirmed with a button and a POST): it
 * restores the recorded state and undoes every later change of logins, cancels a handover and drops every owner
 * confirmation in the household. Other addresses (a Google account outside Gmail / Workspace) get the mail without
 * the link.
 */
@Component
public class IdentityChanges {

    public static final String PRIMARY_CHANGED = "primary_changed";
    public static final String BACKUP_ADDED = "backup_added";
    public static final String BACKUP_REMOVED = "backup_removed";
    public static final String OWNER_TRANSFER = "owner_transfer";
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d.MM.yyyy HH:mm")
            .withZone(ZoneId.of("Europe/Warsaw"));

    private final JdbcClient jdbc;
    private final AuthProperties properties;
    private final LoginIdentities identities;
    private final OwnerGuard guard;
    private final Mailer mailer;
    private final SecureRandom random = new SecureRandom();

    public IdentityChanges(JdbcClient jdbc, AuthProperties properties, LoginIdentities identities, OwnerGuard guard,
                           Mailer mailer) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.identities = identities;
        this.guard = guard;
        this.mailer = mailer;
    }

    /**
     * Records the state before a change (call it before changing anything) and mails the owner's current addresses
     * after the commit. {@code what}: the change in Polish for the mail.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(DevicePrincipal caller, String kind, String what) {
        List<LoginIdentities.Row> before = identities.live(caller.householdId());
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant until = Instant.now().plus(properties.revertWindow());
        jdbc.sql("""
                        INSERT INTO identity_change (id, household_id, kind, device_id, before, revert_token_hash,
                                                     revert_until)
                        SELECT :id, h.id, :kind, :device,
                               jsonb_build_object('ownerPersonId', h.owner_person_id, 'identities',
                                   coalesce((SELECT jsonb_agg(jsonb_build_object('id', i.id, 'role', i.role))
                                             FROM login_identity i WHERE i.household_id = h.id AND i.retired_at IS NULL),
                                            '[]'::jsonb)),
                               :hash, :until
                        FROM household h WHERE h.id = :household""")
                .param("id", Ids.newId()).param("kind", kind).param("device", caller.deviceId())
                .param("hash", Hashing.sha256(token)).param("until", Jdbc.timestamp(until))
                .param("household", caller.householdId()).update();
        String link = properties.publicUrl() + "/revert#" + token;
        String device = caller.deviceName() + (caller.personName() == null ? "" : " (" + caller.personName() + ")");
        mailAll(before, "Zmiana w Twoim domu w RecipeDealer", """
                W Twoim domu w RecipeDealer: %s.
                Kiedy: %s
                Z urządzenia: %s
                """.formatted(what, WHEN.format(Instant.now()), device), link, until);
    }

    /** A mail without a link to the owner's addresses (e.g. the household was deleted: nothing to undo yet). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void inform(UUID householdId, String subject, String text) {
        mailAll(identities.live(householdId), subject, text, null, null);
    }

    private void mailAll(List<LoginIdentities.Row> logins, String subject, String text, String link, Instant until) {
        Set<String> sent = new HashSet<>();
        for (var login : logins) {
            if (!sent.add(login.emailKey())) {
                continue;
            }
            String body = text;
            if (link != null && login.codeLogs()) {
                body += """

                        To nie Ty? Otwórz ten link do %s, żeby cofnąć tę zmianę i wszystkie późniejsze zmiany adresów:
                        %s
                        """.formatted(WHEN.format(until), link);
            } else if (link != null) {
                body += """

                        To nie Ty? Zaloguj się w aplikacji kodem z maila wysłanym na adres zapasowy albo napisz do nas.
                        """;
            }
            mailer.send(new Mail(login.email(), subject, body));
        }
    }

    /**
     * The "Not me" link: restores the owner and logins recorded before that change, undoing it and every later
     * change; 403 {@code invalid_link} for a wrong, used or expired token.
     */
    @Transactional
    public void revert(String token) {
        identities.lock();
        record Change(UUID id, UUID householdId, Instant createdAt) {
        }
        Change change = jdbc.sql("""
                        SELECT c.id, c.household_id, c.created_at FROM identity_change c JOIN household h ON h.id = c.household_id
                        WHERE c.revert_token_hash = :hash AND c.reverted_at IS NULL AND c.revert_until > now()
                          AND h.deleted_at IS NULL
                        FOR UPDATE OF c""")
                .param("hash", Hashing.sha256(token == null ? "" : token.strip()))
                .query((rs, n) -> new Change(Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "household_id"),
                        Jdbc.instant(rs, "created_at")))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "invalid_link",
                        "the link is wrong, used or expired"));
        jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", change.householdId())
                .query().listOfRows();
        String snapshot = "(SELECT (s->>'id')::uuid FROM identity_change c, jsonb_array_elements(c.before->'identities') s WHERE c.id = :change)";
        jdbc.sql("DELETE FROM login_identity WHERE household_id = :household AND created_at >= :at AND id NOT IN " + snapshot)
                .param("household", change.householdId()).param("at", Jdbc.timestamp(change.createdAt()))
                .param("change", change.id()).update();
        // a login that came back (LoginIdentities.add) is kept as long as an older link can still restore it
        jdbc.sql("""
                        UPDATE login_identity i SET retired_at = now(), retired_until = greatest(now(),
                            (SELECT max(o.revert_until) FROM identity_change o
                             WHERE o.household_id = i.household_id AND o.reverted_at IS NULL AND o.created_at < :at
                               AND o.before->'identities' @> jsonb_build_array(jsonb_build_object('id', i.id))))
                        WHERE i.household_id = :household AND i.retired_at IS NULL AND i.id NOT IN """ + snapshot)
                .param("household", change.householdId()).param("at", Jdbc.timestamp(change.createdAt()))
                .param("change", change.id()).update();
        // the snapshot's rows leave the one-live-login-per-role index first, so restoring swapped roles cannot collide
        jdbc.sql("UPDATE login_identity SET retired_at = now() WHERE retired_at IS NULL AND id IN " + snapshot)
                .param("change", change.id()).update();
        jdbc.sql("""
                        UPDATE login_identity i SET retired_at = NULL, retired_until = NULL, role = s.role,
                            person_id = coalesce((c.before->>'ownerPersonId')::uuid, i.person_id)
                        FROM identity_change c, jsonb_to_recordset(c.before->'identities') AS s(id uuid, role text)
                        WHERE c.id = :change AND i.id = s.id""")
                .param("change", change.id()).update();
        UUID owner = jdbc.sql("""
                        UPDATE household h SET owner_person_id = (c.before->>'ownerPersonId')::uuid
                        FROM identity_change c WHERE c.id = :change AND h.id = c.household_id
                        RETURNING h.owner_person_id""")
                .param("change", change.id()).query((rs, n) -> Jdbc.uuid(rs, "owner_person_id")).single();
        if (owner != null) {
            // the former owner may have been removed by the new one meanwhile: it comes back (its devices stay off)
            jdbc.sql("UPDATE person SET deleted_at = NULL, name = coalesce(name, 'Właściciel') WHERE id = :id")
                    .param("id", owner).update();
        }
        jdbc.sql("""
                        UPDATE owner_transfer SET cancelled_at = now()
                        WHERE household_id = :household AND accepted_at IS NULL AND cancelled_at IS NULL""")
                .param("household", change.householdId()).update();
        jdbc.sql("""
                        UPDATE identity_change SET reverted_at = now()
                        WHERE household_id = :household AND reverted_at IS NULL AND created_at >= :at""")
                .param("household", change.householdId()).param("at", Jdbc.timestamp(change.createdAt())).update();
        guard.clearAll(change.householdId());
    }
}
