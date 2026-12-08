package com.gatar.recipedealer.admin;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.household.HouseholdService;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

import tools.jackson.databind.JsonNode;

/**
 * All households with their plan, effective limits and counts; the admin creates, renames and deletes them and hands
 * out invitation codes. Limits: {@link AdminPlanController}.
 */
@RestController
@RequestMapping("/v1/admin/households")
public class AdminHouseholdController {

    private final JdbcClient jdbc;
    private final HouseholdService households;
    private final Limits limits;
    private final AdminPlanController plans;

    public AdminHouseholdController(JdbcClient jdbc, HouseholdService households, Limits limits,
                                    AdminPlanController plans) {
        this.jdbc = jdbc;
        this.households = households;
        this.limits = limits;
        this.plans = plans;
    }

    /** An effective limit: {@code value} null = no limit; {@code source} {@code plan} or {@code override}. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EffectiveLimit(BigDecimal value, String source, Instant overrideUntil) {
    }

    /**
     * {@code limits}: effective limits by key ({@link Limit#key()}); {@code usage}: what the household used; counts are
     * of live users and captures.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AdminHousehold(UUID householdId, String name, String plan, Instant premiumUntil,
                                 Map<String, EffectiveLimit> limits, AdminPlanController.UsageView usage, int users,
                                 int captures, Instant createdAt, Instant deletedAt) {
    }

    @GetMapping
    public List<AdminHousehold> households() {
        return query(null);
    }

    /** Body: {@code name}. Limits: {@code PATCH /v1/admin/households/{householdId}/limits}. */
    @PatchMapping("/{householdId}")
    @Transactional
    public AdminHousehold update(@PathVariable UUID householdId, @RequestBody JsonNode body) {
        if (body == null || !body.isObject()) {
            throw ApiException.badRequest("body must be an object");
        }
        if (query(householdId).isEmpty()) {
            throw new NotFoundException("household " + householdId + " not found");
        }
        if (body.has("name")) {
            jdbc.sql("UPDATE household SET name = :name WHERE id = :id")
                    .param("name", name(body.get("name"))).param("id", householdId).update();
        }
        return query(householdId).getFirst();
    }

    /**
     * A new household without users, beyond the household limit, with the template for new households. Body:
     * {@code name}, optional {@code limits}: overrides on top of the template, as in
     * {@code PATCH /v1/admin/households/{householdId}/limits}.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public AdminHousehold create(@RequestBody JsonNode body, Principal admin) {
        if (body == null || !body.isObject() || !body.has("name")) {
            throw ApiException.badRequest("name is required");
        }
        var overrides = body.has("limits") ? AdminPlanController.settings(body.get("limits")) : null;
        UUID id = households.createHouseholdAsAdmin(name(body.get("name")));
        if (overrides != null) {
            limits.setHouseholdLimits(id, overrides, admin.getName());
        }
        return query(id).getFirst();
    }

    /** Deletes a household with all its users, like its owner would (never the default household). */
    @DeleteMapping("/{householdId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID householdId) {
        households.deleteHousehold(householdId);
    }

    /** A single-use invitation code to a household (48 h); the code is shown only in this answer. */
    @PostMapping("/{householdId}/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    public HouseholdService.InvitationView invite(@PathVariable UUID householdId) {
        return households.createInvitation(householdId, null, "admin");
    }

    @GetMapping("/{householdId}/invitations")
    public List<HouseholdService.InvitationView> invitations(@PathVariable UUID householdId) {
        if (query(householdId).isEmpty()) {
            throw new NotFoundException("household " + householdId + " not found");
        }
        return households.invitations(householdId);
    }

    @DeleteMapping("/{householdId}/invitations/{invitationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeInvitation(@PathVariable UUID householdId, @PathVariable UUID invitationId) {
        households.revokeInvitation(householdId, invitationId);
    }

    private static String name(JsonNode name) {
        if (name == null || !name.isString() || name.asString().isBlank() || name.asString().strip().length() > 100) {
            throw ApiException.badRequest("name must be 1-100 characters");
        }
        return name.asString().strip();
    }

    private record Row(UUID id, String name, int users, int captures, Instant createdAt, Instant deletedAt) {
    }

    private List<AdminHousehold> query(UUID householdId) {
        return jdbc.sql("""
                        SELECT h.id, h.name, h.created_at, h.deleted_at,
                               (SELECT count(*) FROM app_user u WHERE u.household_id = h.id AND u.deleted_at IS NULL) AS users,
                               (SELECT count(*) FROM capture c WHERE c.household_id = h.id) AS captures
                        FROM household h
                        WHERE CAST(:id AS uuid) IS NULL OR h.id = :id
                        ORDER BY h.created_at""")
                .param("id", householdId)
                .query((rs, n) -> new Row(Jdbc.uuid(rs, "id"), rs.getString("name"), rs.getInt("users"),
                        rs.getInt("captures"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "deleted_at")))
                .list()
                .stream()
                .map(row -> {
                    var effective = limits.effective(row.id());
                    Map<String, EffectiveLimit> byKey = new LinkedHashMap<>();
                    for (Limit limit : Limit.values()) {
                        var e = effective.get(limit);
                        byKey.put(limit.key(), new EffectiveLimit(e.value(), e.source(), e.overrideUntil()));
                    }
                    return new AdminHousehold(row.id(), row.name(), effective.plan().plan(),
                            effective.plan().premiumUntil(), byKey, plans.usage(row.id()), row.users(), row.captures(),
                            row.createdAt(), row.deletedAt());
                })
                .toList();
    }
}
