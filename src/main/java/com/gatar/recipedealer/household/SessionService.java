package com.gatar.recipedealer.household;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.auth.LoginRateLimiter;
import com.gatar.recipedealer.auth.RestoreKeys;
import com.gatar.recipedealer.auth.Session;
import com.gatar.recipedealer.auth.Tickets;
import com.gatar.recipedealer.auth.VerifiedIdentity;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * The three ways a device gets a token (docs/accounts-simplification.md §2, §5, §6): a login ticket (the owner's
 * device, or a new household), a pairing code from any device of the household (never as the owner), and the restore
 * secret from Block Store (a new device of the same person; the old one stays). Each runs under the household row lock
 * and takes a device slot ({@link DeviceSlots#makeRoom}).
 */
@Service
public class SessionService {

    static final String PAIRING_KEY = "pairing";
    static final String RESTORE_KEY = "restore";

    private final JdbcClient jdbc;
    private final DeviceTokenService tokens;
    private final Tickets tickets;
    private final LoginIdentities identities;
    private final HouseholdService households;
    private final OwnerGuard guard;
    private final DeviceSlots slots;
    private final LoginRateLimiter rateLimiter;
    private final RestoreKeys restoreKeys;

    public SessionService(JdbcClient jdbc, DeviceTokenService tokens, Tickets tickets, LoginIdentities identities,
                          HouseholdService households, OwnerGuard guard, DeviceSlots slots,
                          LoginRateLimiter rateLimiter, RestoreKeys restoreKeys) {
        this.restoreKeys = restoreKeys;
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.tickets = tickets;
        this.identities = identities;
        this.households = households;
        this.guard = guard;
        this.slots = slots;
        this.rateLimiter = rateLimiter;
    }

    /** A new device: {@code token} for the API, {@code me} as {@code GET /v1/me} returns it. */
    public record SessionView(String token, HouseholdService.MeView me) {
    }

    /**
     * A restored household: {@code token} of the owner's new device, null when the call came from a paused device of
     * the household (it keeps its token); {@code me} as {@code GET /v1/me} for the device.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record RestoreView(String token, HouseholdService.MeView me) {
    }

    /**
     * The owner restores the deleted household their login opens (stage 8; {@code freshStart}: "Zacznij od nowa").
     * A paused device of that household ({@code paused}) works again and, if it is the owner's, gets the owner's
     * confirmation; any other caller gets a new device of the owner. 409 {@code nothing_to_restore} (the login opens
     * no deleted household), {@code household_not_deleted}, {@code restore_period_over}, {@code device_limit_reached}.
     */
    @Transactional
    public RestoreView restoreHousehold(String ticket, boolean freshStart, String deviceName, String deviceModel,
                                        UUID replaceDeviceId, DeviceTokenService.Paused paused) {
        VerifiedIdentity identity = tickets.consume(ticket);
        identities.lock();
        UUID householdId = identities.match(identity).householdId();
        if (householdId == null) {
            throw ApiException.conflict("nothing_to_restore", "this login opens no deleted household");
        }
        UUID owner = guard.owner(householdId);
        boolean pausedHere = paused != null && paused.principal().householdId().equals(householdId);
        households.restore(householdId, freshStart, pausedHere ? "z urządzenia " + paused.principal().deviceName()
                : "z nowego urządzenia");
        if (pausedHere) {
            if (paused.principal().personId().equals(owner)) {
                guard.confirm(paused.principal().deviceId());
            }
            return new RestoreView(null, households.me(paused.principal()));
        }
        if (deviceName == null || deviceName.isBlank()) {
            throw ApiException.badRequest("deviceName is required");
        }
        slots.makeRoom(householdId, replaceDeviceId);
        Session session = tokens.issue(owner, deviceName, deviceModel);
        guard.confirm(session.deviceId());
        SessionView view = view(session);
        return new RestoreView(view.token(), view.me());
    }

    /** What a pairing code opens, without using it up (§5: "Kim jesteś?" and the device limit). */
    public record PairPreview(Tickets.HouseholdRef household, String code) {
    }

    /**
     * Logs a device in with a ticket. The login opens a household → a device of the chosen person there
     * ({@code personId}, or a new person {@code personName}); a device of the owner gets the owner's confirmation. No
     * household → a new one (§2) with the caller as its owner; an address that belongs to a household but does not
     * open it (a Google account's address outside Gmail and Workspace) → 409 {@code email_has_household}.
     * {@code language}: of a new household's starter tags, ignored otherwise.
     */
    @Transactional
    public SessionView logIn(String ticket, UUID personId, String personName, String householdName, String language,
                             String deviceName, String deviceModel, UUID replaceDeviceId) {
        VerifiedIdentity identity = tickets.consume(ticket);
        identities.lock();
        var match = identities.match(identity);
        if (match.householdId() == null) {
            identities.requireFree(identity, null);
            if (personName == null || personName.isBlank()) {
                throw ApiException.badRequest("personName is required for a new household");
            }
            UUID owner = households.found(identity, personName, householdName, language);
            Session session = tokens.issue(owner, deviceName, deviceModel);
            guard.confirm(session.deviceId());
            return view(session);
        }
        UUID householdId = match.householdId();
        households.lockHousehold(householdId);
        requireLive(householdId);
        UUID person = person(householdId, personId, personName);
        slots.makeRoom(householdId, replaceDeviceId);
        Session session = tokens.issue(person, deviceName, deviceModel);
        if (person.equals(guard.owner(householdId))) {
            guard.confirm(session.deviceId());
        }
        return view(session);
    }

    /** 403 {@code invalid_pairing_code} (counted in the rate limiter under {@value #PAIRING_KEY}). */
    @Transactional(readOnly = true)
    public PairPreview preview(String code) {
        rateLimiter.check(PAIRING_KEY);
        UUID householdId = code(code).householdId();
        return new PairPreview(tickets.household(householdId), HouseholdService.normalizeCode(code));
    }

    /**
     * Joins with a pairing code: a device of an existing person (not the owner: 403 {@code owner_identity_required})
     * or of a new one. The code is used up.
     */
    @Transactional
    public SessionView pair(String code, UUID personId, String personName, String deviceName, String deviceModel,
                            UUID replaceDeviceId) {
        rateLimiter.check(PAIRING_KEY);
        Code found = code(code);
        households.lockHousehold(found.householdId());
        requireLive(found.householdId());
        if (personId != null && personId.equals(guard.owner(found.householdId()))) {
            throw HouseholdService.ownerIdentityRequired();
        }
        UUID person = person(found.householdId(), personId, personName);
        slots.makeRoom(found.householdId(), replaceDeviceId);
        Session session = tokens.issue(person, deviceName, deviceModel);
        int used = jdbc.sql("""
                        UPDATE pairing_code SET used_at = now(), used_by_device = :device
                        WHERE id = :id AND used_at IS NULL AND revoked_at IS NULL""")
                .param("device", session.deviceId()).param("id", found.id()).update();
        if (used == 0) {
            throw invalidCode();
        }
        return view(session);
    }

    /**
     * Exchanges a restore ticket (a verified restore key, {@link RestoreKeys}) for a new device of the same person, or
     * of {@code personId} (the owner only when the old device was the owner's). The key is used up; the old device
     * keeps working. Name and model default to the old device's. 403 {@code invalid_restore_key}.
     */
    @Transactional
    public SessionView rotate(String restoreTicket, UUID personId, String deviceName, String deviceModel,
                              UUID replaceDeviceId) {
        rateLimiter.check(RESTORE_KEY);
        record Old(UUID deviceId, UUID personId, UUID householdId, String name, String model) {
        }
        UUID ticketDevice = restoreKeys.consume(restoreTicket);
        Old old = jdbc.sql("""
                        SELECT d.id, d.user_id, p.household_id, d.device_name, d.device_model
                        FROM device_token d JOIN person p ON p.id = d.user_id JOIN household h ON h.id = p.household_id
                        WHERE d.id = :device AND d.revoked_at IS NULL AND p.deleted_at IS NULL AND h.deleted_at IS NULL""")
                .param("device", ticketDevice)
                .query((rs, n) -> new Old(Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "user_id"), Jdbc.uuid(rs, "household_id"),
                        rs.getString("device_name"), rs.getString("device_model")))
                .optional()
                .orElseThrow(RestoreKeys::invalid);
        households.lockHousehold(old.householdId());
        UUID person = old.personId();
        if (personId != null && !personId.equals(old.personId())) {
            households.requirePerson(old.householdId(), personId);
            if (personId.equals(guard.owner(old.householdId()))) {
                throw HouseholdService.ownerIdentityRequired();
            }
            person = personId;
        }
        slots.makeRoom(old.householdId(), replaceDeviceId);
        Session session = tokens.issue(person, deviceName == null || deviceName.isBlank() ? old.name() : deviceName,
                deviceModel == null || deviceModel.isBlank() ? old.model() : deviceModel);
        return view(session);
    }


    private record Code(UUID id, UUID householdId) {
    }

    /** A usable pairing code of a live household and live person; wrong ones count as failures. */
    private Code code(String code) {
        String normalized = HouseholdService.normalizeCode(code);
        return jdbc.sql("""
                        SELECT c.id, c.household_id FROM pairing_code c
                        JOIN person p ON p.id = c.person_id JOIN household h ON h.id = c.household_id
                        WHERE c.code_hash = :hash AND c.used_at IS NULL AND c.revoked_at IS NULL
                          AND c.expires_at > now() AND p.deleted_at IS NULL AND h.deleted_at IS NULL""")
                .param("hash", Hashing.sha256(normalized))
                .query((rs, n) -> new Code(Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "household_id")))
                .optional()
                .orElseThrow(() -> {
                    rateLimiter.failure(PAIRING_KEY);
                    return invalidCode();
                });
    }

    private static ApiException invalidCode() {
        return new ApiException(HttpStatus.FORBIDDEN, "invalid_pairing_code",
                "the code is wrong, expired or was already used");
    }

    /** {@code personId} of the household, or a new person {@code personName}; exactly one of them. */
    private UUID person(UUID householdId, UUID personId, String personName) {
        if ((personId == null) == (personName == null || personName.isBlank())) {
            throw ApiException.badRequest("give either personId or personName");
        }
        if (personId != null) {
            households.requirePerson(householdId, personId);
            return personId;
        }
        return tokens.createPerson(householdId, personName);
    }

    /** 409 {@code household_deleted} (with {@code restorableUntil} while its owner can still restore it). */
    private void requireLive(UUID householdId) {
        boolean deleted = jdbc.sql("SELECT deleted_at IS NOT NULL FROM household WHERE id = :id")
                .param("id", householdId).query(Boolean.class).single();
        if (deleted) {
            var error = ApiException.conflict("household_deleted", "the household was deleted");
            households.restorable(householdId).ifPresent(h -> error.with("restorableUntil", h.restorableUntil())
                    .with("householdName", h.name()));
            throw error;
        }
    }

    private SessionView view(Session session) {
        String deviceName = jdbc.sql("SELECT device_name FROM device_token WHERE id = :id")
                .param("id", session.deviceId()).query(String.class).single();
        var principal = new DevicePrincipal(session.personId(), session.personName(), session.deviceId(), deviceName,
                session.householdId());
        return new SessionView(session.token(), households.me(principal));
    }
}
