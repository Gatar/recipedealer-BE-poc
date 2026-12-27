package com.gatar.recipedealer.admin;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.purge.PurgeService;
import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.auth.EmailCodes;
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
 * All households with their plan, effective limits, owner and counts; the admin creates, renames and deletes them.
 * Limits: {@link AdminPlanController}.
 */
@RestController
@RequestMapping("/v1/admin/households")
public class AdminHouseholdController {

    private final JdbcClient jdbc;
    private final HouseholdService households;
    private final Limits limits;
    private final AdminPlanController plans;
    private final EmailCodes codes;
    private final PurgeService purge;

    public AdminHouseholdController(JdbcClient jdbc, HouseholdService households, Limits limits,
                                    AdminPlanController plans, EmailCodes codes, PurgeService purge) {
        this.codes = codes;
        this.purge = purge;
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
     * {@code limits}: effective limits by key ({@link Limit#key()}); {@code usage}: what the household used;
     * {@code ownerName} null: no owner (a migrated household until a former owner claims it, or one the admin created);
     * counts are of live persons, working devices and captures; {@code tester}: a Google Play tester's household, ticked by
     * the admin (only here, never sent to the app, no effect on limits).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AdminHousehold(UUID householdId, String name, String plan, Instant premiumUntil,
                                 Map<String, EffectiveLimit> limits, AdminPlanController.UsageView usage,
                                 UUID ownerPersonId, String ownerName, List<String> ownerLogins, int persons,
                                 int devices, int captures, Instant createdAt, Instant deletedAt,
                                 Instant purgeAfter, boolean tester) {
    }

    @GetMapping
    public List<AdminHousehold> households() {
        return query(null);
    }

    /** Body, each optional: {@code name}, {@code tester}. Limits: {@code PATCH /v1/admin/households/{householdId}/limits}. */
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
        if (body.has("tester")) {
            if (!body.get("tester").isBoolean()) {
                throw ApiException.badRequest("tester must be true or false");
            }
            jdbc.sql("UPDATE household SET tester = :tester WHERE id = :id")
                    .param("tester", body.get("tester").asBoolean()).param("id", householdId).update();
        }
        return query(householdId).getFirst();
    }

    /**
     * A new household without persons, beyond the household limit, with the template for new households. Body:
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

    /**
     * Deletes a household like its owner would (never the default household): restorable for the restore period, an
     * empty one for good at once.
     */
    @DeleteMapping("/{householdId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void delete(@PathVariable UUID householdId, Principal admin) {
        households.deleteHousehold(householdId, "przez administratora RecipeDealer");
        record(householdId, "delete", null, admin);
    }

    /** Restores a deleted household within its restore period (409 {@code household_not_deleted} / {@code restore_period_over}). */
    @PostMapping("/{householdId}/restore")
    @Transactional
    public AdminHousehold restore(@PathVariable UUID householdId, Principal admin) {
        requireHousehold(householdId);
        households.restore(householdId, false, "przez administratora RecipeDealer");
        record(householdId, "restore", null, admin);
        return query(householdId).getFirst();
    }

    /**
     * Sends a login code to the owner's primary or backup address ({@code {"address": "primary" | "backup"}}), only
     * one that logs in with an e-mail code (409 {@code no_code_address}): the owner lost the app and Google.
     */
    @PostMapping("/{householdId}/login-code")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    public void loginCode(@PathVariable UUID householdId, @RequestBody JsonNode body, Principal admin) {
        requireHousehold(householdId);
        String role = body == null ? "" : body.path("address").asString("");
        if (!role.equals(LoginIdentities.PRIMARY) && !role.equals(LoginIdentities.BACKUP)) {
            throw ApiException.badRequest("address must be primary or backup");
        }
        String email = jdbc.sql("""
                        SELECT email FROM login_identity
                        WHERE household_id = :id AND role = :role AND kind = 'email' AND retired_at IS NULL""")
                .param("id", householdId).param("role", role).query(String.class).optional()
                .orElseThrow(() -> ApiException.conflict("no_code_address",
                        "the household has no " + role + " address that logs in with an e-mail code"));
        codes.start(email, "login");
        record(householdId, "login_code", role, admin);
    }

    /**
     * Deletes a household for good now (the owner asked for it): deleted first if it is not yet, then purged; a job
     * running for one of its captures delays the purge to the next pass of the purge poller.
     */
    @PostMapping("/{householdId}/purge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void purge(@PathVariable UUID householdId, Principal admin) {
        requireHousehold(householdId);
        households.deleteHousehold(householdId, "przez administratora RecipeDealer, na Twoją prośbę", true);
        record(householdId, "purge", null, admin);
        purge.purgeHousehold(householdId);
    }

    private void requireHousehold(UUID householdId) {
        if (query(householdId).isEmpty()) {
            throw new NotFoundException("household " + householdId + " not found");
        }
    }

    private void record(UUID householdId, String action, String detail, Principal admin) {
        jdbc.sql("""
                        INSERT INTO admin_action (id, household_id, action, detail, admin)
                        VALUES (:id, :household, :action, :detail, :admin)""")
                .param("id", Ids.newId()).param("household", householdId).param("action", action)
                .param("detail", detail).param("admin", admin.getName()).update();
    }

    private static String name(JsonNode name) {
        if (name == null || !name.isString() || name.asString().isBlank() || name.asString().strip().length() > 100) {
            throw ApiException.badRequest("name must be 1-100 characters");
        }
        return name.asString().strip();
    }

    private record Row(UUID id, String name, UUID owner, String ownerName, List<String> logins, int persons,
                       int devices, int captures, Instant createdAt, Instant deletedAt, Instant purgeAfter, boolean tester) {
    }

    private List<AdminHousehold> query(UUID householdId) {
        return jdbc.sql("""
                        SELECT h.id, h.name, h.tester, h.created_at, h.deleted_at, coalesce(h.purge_after, h.deleted_at) AS purge_after,
                               h.owner_person_id, o.name AS owner_name,
                               ARRAY(SELECT l.email || ' (' || l.kind || ', ' || l.role || ')' FROM login_identity l
                                     WHERE l.household_id = h.id AND l.retired_at IS NULL ORDER BY l.role DESC) AS logins,
                               (SELECT count(*) FROM person u WHERE u.household_id = h.id AND u.deleted_at IS NULL) AS persons,
                               (SELECT count(*) FROM device_token d JOIN person u ON u.id = d.user_id
                                WHERE u.household_id = h.id AND u.deleted_at IS NULL AND d.revoked_at IS NULL) AS devices,
                               (SELECT count(*) FROM capture c WHERE c.household_id = h.id) AS captures
                        FROM household h LEFT JOIN person o ON o.id = h.owner_person_id
                        WHERE CAST(:id AS uuid) IS NULL OR h.id = :id
                        ORDER BY h.created_at""")
                .param("id", householdId)
                .query((rs, n) -> new Row(Jdbc.uuid(rs, "id"), rs.getString("name"),
                        Jdbc.uuid(rs, "owner_person_id"), rs.getString("owner_name"),
                        List.of((String[]) rs.getArray("logins").getArray()), rs.getInt("persons"),
                        rs.getInt("devices"), rs.getInt("captures"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "deleted_at"),
                        Jdbc.instant(rs, "purge_after"), rs.getBoolean("tester")))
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
                            effective.plan().premiumUntil(), byKey, plans.usage(row.id()), row.owner(), row.ownerName(),
                            row.logins(), row.persons(), row.devices(), row.captures(),
                            row.createdAt(), row.deletedAt(), row.purgeAfter(), row.tester());
                })
                .toList();
    }
}
