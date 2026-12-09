package com.gatar.recipedealer.household;

import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.auth.AuthProperties;
import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * The owner's confirmation (§7): owner-only actions need the owner to have logged in (Google or e-mail code) on the
 * device that calls them. The confirmation is kept with that device for 15 minutes, never sent with the action, so
 * there is nothing to intercept. On a device of another person it serves one action; actions that change the owner's
 * logins (primary or backup address, handover, deleting the household) always use it up.
 */
@Component
public class OwnerGuard {

    private final JdbcClient jdbc;
    private final AuthProperties properties;

    public OwnerGuard(JdbcClient jdbc, AuthProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** What an owner-only action may do; who the owner is. */
    public enum Use {
        /** Ordinary owner action: the confirmation stays for its 15 minutes on the owner's own device. */
        KEEP,
        /** Changes the owner's logins or the household itself: always used up. */
        IDENTITY
    }

    /** The household's owner, or null (a migrated household nobody claimed yet). */
    public UUID owner(UUID householdId) {
        return jdbc.sql("SELECT owner_person_id FROM household WHERE id = :id").param("id", householdId)
                .query((rs, n) -> Jdbc.uuid(rs, "owner_person_id")).optional().orElse(null);
    }

    /**
     * Checks the calling device's confirmation and uses it up where the rules say so (in the action's transaction, so
     * a failed action keeps it). 409 {@code owner_missing} without an owner, 403 {@code owner_confirmation_required}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void require(DevicePrincipal caller, Use use) {
        UUID owner = owner(caller.householdId());
        if (owner == null) {
            throw ApiException.conflict("owner_missing", "the household has no owner yet; a former owner claims it first");
        }
        boolean confirmed = jdbc.sql("""
                        SELECT coalesce(owner_confirmed_until > now(), false) FROM device_token WHERE id = :id FOR UPDATE""")
                .param("id", caller.deviceId()).query(Boolean.class).optional().orElse(false);
        if (!confirmed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "owner_confirmation_required",
                    "the owner confirms with Google or an e-mail code on this device first");
        }
        if (use == Use.IDENTITY || !owner.equals(caller.personId())) {
            jdbc.sql("UPDATE device_token SET owner_confirmed_until = NULL WHERE id = :id")
                    .param("id", caller.deviceId()).update();
        }
    }

    /** The owner logged in on this device: confirmed for 15 minutes. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Instant confirm(UUID deviceId) {
        return jdbc.sql("""
                        UPDATE device_token SET owner_confirmed_until = now() + make_interval(secs => :ttl)
                        WHERE id = :id RETURNING owner_confirmed_until""")
                .param("ttl", (double) properties.ownerConfirmationTtl().toSeconds()).param("id", deviceId)
                .query((rs, n) -> Jdbc.instant(rs, "owner_confirmed_until")).single();
    }

    /** Drops every confirmation in the household (the owner or its logins changed). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void clearAll(UUID householdId) {
        jdbc.sql("""
                        UPDATE device_token SET owner_confirmed_until = NULL
                        WHERE owner_confirmed_until IS NOT NULL
                          AND user_id IN (SELECT id FROM person WHERE household_id = :household)""")
                .param("household", householdId).update();
    }
}
