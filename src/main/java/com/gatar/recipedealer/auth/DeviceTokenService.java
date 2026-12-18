package com.gatar.recipedealer.auth;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * Persons and their devices. A token does not expire; the server keeps only its SHA-256. Every new session adds a
 * device (names are not unique since the accounts rebuild, V28). A revoked device keeps its token hash, so the app
 * learns it was revoked (401 {@code device_revoked}) instead of a plain 401.
 */
@Service
public class DeviceTokenService {

    static final String TOKEN_PREFIX = "rd_";
    public static final int MAX_PERSON_NAME = 50;

    private final JdbcClient jdbc;
    private final SecureRandom random = new SecureRandom();

    public DeviceTokenService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Admin enrollment: the device's token (no restore secret: the app asks for one when it needs it). */
    public record Enrollment(String token, UUID personId, UUID deviceId) {
    }

    public record Device(UUID deviceId, String deviceName, String deviceModel, UUID personId, String personName,
                         UUID householdId, Instant createdAt, Instant lastUsedAt, Instant revokedAt) {
    }

    /** What a bearer token stands for: a working device, a revoked one, or nothing. */
    public sealed interface Authentication {
    }

    public record Valid(DevicePrincipal principal) implements Authentication {
    }

    /**
     * The token's device stopped working; {@code reason} tells the app what to show: {@code person_removed} (the
     * person left or was removed), {@code household_deleted}, else {@code device_revoked}.
     */
    public record Revoked(String reason) implements Authentication {
    }

    /**
     * A working device of a deleted household that can still be restored until {@code restorableUntil} (stage 8):
     * 403 {@code household_deleted}; restoring the household makes it work again.
     */
    public record Paused(DevicePrincipal principal, String householdName, Instant restorableUntil)
            implements Authentication {
    }

    public record Unknown() implements Authentication {
    }

    /** A new person in the household (no uniqueness: two "Ania" are fine). 400 for a name outside 1–50 characters. */
    @Transactional
    public UUID createPerson(UUID householdId, String name) {
        UUID id = Ids.newId();
        jdbc.sql("INSERT INTO person (id, name, household_id) VALUES (:id, :name, :household)")
                .param("id", id).param("name", personName(name)).param("household", householdId).update();
        return id;
    }

    /** Admin enrollment and tests: a new person with its first device. */
    @Transactional
    public Enrollment enroll(UUID householdId, String personName, String deviceName) {
        UUID personId = createPerson(householdId, personName);
        return enrollPerson(personId, deviceName);
    }

    /** Admin enrollment for an existing person. */
    @Transactional
    public Enrollment enrollPerson(UUID personId, String deviceName) {
        Session session = issue(personId, deviceName, null);
        return new Enrollment(session.token(), personId, session.deviceId());
    }

    /** A new device of a live person with a new token (returned only here). Device limits are the caller's. */
    @Transactional
    public Session issue(UUID personId, String deviceName, String deviceModel) {
        String token = newSecret(TOKEN_PREFIX);
        record Person(String name, UUID householdId) {
        }
        Person person = jdbc.sql("SELECT name, household_id FROM person WHERE id = :id AND deleted_at IS NULL")
                .param("id", personId)
                .query((rs, n) -> new Person(rs.getString("name"), Jdbc.uuid(rs, "household_id")))
                .optional()
                .orElseThrow(() -> new com.gatar.recipedealer.web.NotFoundException("person " + personId + " not found"));
        UUID deviceId = Ids.newId();
        jdbc.sql("""
                        INSERT INTO device_token (id, user_id, device_name, device_model, token_hash)
                        VALUES (:id, :person, :name, :model, :hash)""")
                .param("id", deviceId)
                .param("person", personId)
                .param("name", deviceName(deviceName))
                .param("model", deviceModel(deviceModel))
                .param("hash", Hashing.sha256(token))
                .update();
        return new Session(token, deviceId, personId, person.name(), person.householdId());
    }

    /**
     * Removes a person for good: the name goes, the devices are revoked (they learn it from 401
     * {@code device_revoked}), edit locks and the person's pairing code go. The row stays because captures, revisions
     * and the AI ledger point to it (shown without a name). Returns false for an unknown person; twice is a no-op.
     */
    @Transactional
    public boolean deletePerson(UUID personId) {
        int updated = jdbc.sql("UPDATE person SET deleted_at = coalesce(deleted_at, now()), name = NULL WHERE id = :id")
                .param("id", personId).update();
        if (updated == 0) {
            return false;
        }
        jdbc.sql("""
                        UPDATE device_token SET revoked_at = coalesce(revoked_at, now()), device_name = NULL,
                                                owner_confirmed_until = NULL
                        WHERE user_id = :id""").param("id", personId).update();
        jdbc.sql("DELETE FROM crash_report WHERE device_id IN (SELECT id FROM device_token WHERE user_id = :id)")
                .param("id", personId).update();
        jdbc.sql("DELETE FROM feedback WHERE person_id = :id").param("id", personId).update();
        jdbc.sql("DELETE FROM recipe_lock WHERE user_id = :id").param("id", personId).update();
        jdbc.sql("UPDATE pairing_code SET revoked_at = now() WHERE person_id = :id AND used_at IS NULL AND revoked_at IS NULL")
                .param("id", personId).update();
        jdbc.sql("""
                        UPDATE owner_transfer SET cancelled_at = now()
                        WHERE to_person_id = :id AND accepted_at IS NULL AND cancelled_at IS NULL""")
                .param("id", personId).update();
        return true;
    }

    /** Looks up a token and records its use (at most once per minute per device). */
    public Authentication authenticate(String token) {
        if (!token.startsWith(TOKEN_PREFIX)) {
            return new Unknown();
        }
        record Row(DevicePrincipal principal, boolean working, boolean personGone, boolean householdGone,
                   boolean paused, String householdName, Instant restorableUntil) {
        }
        var row = jdbc.sql("""
                        SELECT d.id AS device_id, d.device_name, u.id AS person_id, u.name AS person_name, u.household_id,
                               d.revoked_at IS NULL AND u.deleted_at IS NULL AND h.deleted_at IS NULL AS working,
                               u.deleted_at IS NOT NULL AS person_gone, h.deleted_at IS NOT NULL AS household_gone,
                               d.revoked_at IS NULL AND u.deleted_at IS NULL AND h.deleted_at IS NOT NULL
                                   AND h.purge_after > now() AS paused,
                               h.name AS household_name, h.purge_after
                        FROM device_token d JOIN person u ON u.id = d.user_id JOIN household h ON h.id = u.household_id
                        WHERE d.token_hash = :hash""")
                .param("hash", Hashing.sha256(token))
                .query((rs, n) -> new Row(new DevicePrincipal(Jdbc.uuid(rs, "person_id"), rs.getString("person_name"),
                        Jdbc.uuid(rs, "device_id"), rs.getString("device_name"), Jdbc.uuid(rs, "household_id")),
                        rs.getBoolean("working"), rs.getBoolean("person_gone"), rs.getBoolean("household_gone"),
                        rs.getBoolean("paused"), rs.getString("household_name"), Jdbc.instant(rs, "purge_after")))
                .optional();
        if (row.isEmpty()) {
            return new Unknown();
        }
        if (row.get().paused()) {
            return new Paused(row.get().principal(), row.get().householdName(), row.get().restorableUntil());
        }
        if (!row.get().working()) {
            return new Revoked(row.get().householdGone() ? "household_deleted"
                    : row.get().personGone() ? "person_removed" : "device_revoked");
        }
        jdbc.sql("""
                        UPDATE device_token SET last_used_at = now()
                        WHERE id = :id AND (last_used_at IS NULL OR last_used_at < now() - interval '1 minute')""")
                .param("id", row.get().principal().deviceId())
                .update();
        return new Valid(row.get().principal());
    }

    /** Admin: all devices of live persons. */
    public List<Device> devices() {
        return jdbc.sql("""
                        SELECT d.id, d.device_name, d.device_model, d.created_at, d.last_used_at, d.revoked_at,
                               u.id AS person_id, u.name AS person_name, u.household_id
                        FROM device_token d JOIN person u ON u.id = d.user_id
                        WHERE u.deleted_at IS NULL
                        ORDER BY u.name, d.created_at""")
                .query((rs, n) -> new Device(Jdbc.uuid(rs, "id"), rs.getString("device_name"),
                        rs.getString("device_model"), Jdbc.uuid(rs, "person_id"), rs.getString("person_name"),
                        Jdbc.uuid(rs, "household_id"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "last_used_at"),
                        Jdbc.instant(rs, "revoked_at")))
                .list();
    }

    /** Renames a device (names need not be unique); returns false if the device does not exist. */
    @Transactional
    public boolean rename(UUID deviceId, String deviceName) {
        return jdbc.sql("UPDATE device_token SET device_name = :name WHERE id = :id")
                .param("name", deviceName(deviceName)).param("id", deviceId).update() > 0;
    }

    /** Revokes a device and deletes its crash reports; returns false if it does not exist. Twice is a no-op. */
    @Transactional
    public boolean revoke(UUID deviceId) {
        jdbc.sql("DELETE FROM crash_report WHERE device_id = :id").param("id", deviceId).update();
        return jdbc.sql("""
                        UPDATE device_token SET revoked_at = coalesce(revoked_at, now()), owner_confirmed_until = NULL
                        WHERE id = :id""")
                .param("id", deviceId)
                .update() > 0;
    }

    /** 1–50 characters after trimming, else 400. */
    public static String personName(String name) {
        String stripped = name == null ? "" : name.strip();
        if (stripped.isEmpty() || stripped.length() > MAX_PERSON_NAME) {
            throw ApiException.badRequest("personName must be 1-" + MAX_PERSON_NAME + " characters");
        }
        return stripped;
    }

    /** 1–100 characters after trimming, else 400. */
    public static String deviceName(String name) {
        String stripped = name == null ? "" : name.strip();
        if (stripped.isEmpty() || stripped.length() > 100) {
            throw ApiException.badRequest("deviceName must be 1-100 characters");
        }
        return stripped;
    }

    /** Null for none; at most 100 characters, else 400. */
    public static String deviceModel(String model) {
        String stripped = model == null ? "" : model.strip();
        if (stripped.length() > 100) {
            throw ApiException.badRequest("deviceModel must be at most 100 characters");
        }
        return stripped.isEmpty() ? null : stripped;
    }

    private String newSecret(String prefix) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
