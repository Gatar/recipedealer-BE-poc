package com.gatar.recipedealer.household;

import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.web.ApiException;

/**
 * The household's working devices against its {@code devices} limit (10, §1). A device joining a full household
 * replaces the least recently used one (oldest {@code last_used_at}, never used = its creation), whoever it belongs to,
 * once the joiner confirms it ({@code replaceDeviceId}); otherwise 409 {@code device_limit_reached} with the
 * {@code replaceCandidate}.
 */
@Component
public class DeviceSlots {

    private final JdbcClient jdbc;
    private final Limits limits;
    private final DeviceTokenService tokens;

    public DeviceSlots(JdbcClient jdbc, Limits limits, DeviceTokenService tokens) {
        this.jdbc = jdbc;
        this.limits = limits;
        this.tokens = tokens;
    }

    /** The device a new one would replace. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Candidate(UUID deviceId, String deviceName, UUID personId, String personName, Instant lastUsedAt) {
    }

    /** {@code limit} null = no limit; {@code replaceCandidate} only while the household is full. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record State(Long limit, int count, Candidate replaceCandidate) {
    }

    public State state(UUID householdId) {
        Long limit = limits.effective(householdId).count(Limit.DEVICES);
        int count = count(householdId);
        return new State(limit, count, limit != null && count >= limit ? candidate(householdId) : null);
    }

    /**
     * Makes room for one more device; the caller holds the household lock. With a full household:
     * {@code replaceDeviceId} = the candidate → that device is revoked; otherwise 409 {@code device_limit_reached}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void makeRoom(UUID householdId, UUID replaceDeviceId) {
        Long limit = limits.effective(householdId).count(Limit.DEVICES);
        if (limit == null || count(householdId) < limit) {
            return;
        }
        Candidate candidate = candidate(householdId);
        if (candidate != null && candidate.deviceId().equals(replaceDeviceId) && count(householdId) == limit) {
            tokens.revoke(candidate.deviceId());
            return;
        }
        throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "device_limit_reached",
                "the household has " + limit + " devices; replace the least recently used one")
                .with("replaceCandidate", candidate);
    }

    private int count(UUID householdId) {
        return jdbc.sql("""
                        SELECT count(*) FROM device_token d JOIN person p ON p.id = d.user_id
                        WHERE p.household_id = :household AND p.deleted_at IS NULL AND d.revoked_at IS NULL""")
                .param("household", householdId).query(Integer.class).single();
    }

    private Candidate candidate(UUID householdId) {
        return jdbc.sql("""
                        SELECT d.id, d.device_name, p.id AS person_id, p.name, d.last_used_at
                        FROM device_token d JOIN person p ON p.id = d.user_id
                        WHERE p.household_id = :household AND p.deleted_at IS NULL AND d.revoked_at IS NULL
                        ORDER BY coalesce(d.last_used_at, d.created_at), d.created_at LIMIT 1""")
                .param("household", householdId)
                .query((rs, n) -> new Candidate(Jdbc.uuid(rs, "id"), rs.getString("device_name"),
                        Jdbc.uuid(rs, "person_id"), rs.getString("name"), Jdbc.instant(rs, "last_used_at")))
                .optional().orElse(null);
    }
}
