package com.gatar.recipedealer.admin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.Principal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.household.LlmBudget;
import com.gatar.recipedealer.plan.AiLedger;
import com.gatar.recipedealer.plan.Alarms;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.plan.Limits.Setting;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

import tools.jackson.databind.JsonNode;

/**
 * Plans and limits without a deployment: values of the plans, overrides per household (optionally until a date), the
 * template copied to new households, premium from the admin, extra AI recipes, and the history of every change. Also
 * the alarms the server raises for the admin.
 */
@RestController
public class AdminPlanController {

    static final int MAX_CHANGES = 200;
    private static final BigDecimal MAX_VALUE = new BigDecimal("99999999");

    private final Limits limits;
    private final AiLedger ledger;
    private final LlmBudget budget;
    private final Alarms alarms;
    private final JdbcClient jdbc;

    public AdminPlanController(Limits limits, AiLedger ledger, LlmBudget budget, Alarms alarms, JdbcClient jdbc) {
        this.limits = limits;
        this.ledger = ledger;
        this.budget = budget;
        this.alarms = alarms;
        this.jdbc = jdbc;
    }

    /** A setting in the API: {@code value} null = no limit; {@code until} null = no end. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SettingView(BigDecimal value, Instant until) {

        static SettingView of(Setting setting) {
            return setting == null ? null : new SettingView(setting.value(), setting.until());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PlansView(Map<String, Map<String, BigDecimal>> plans, Map<String, SettingView> template,
                            List<Limits.Change> changes) {
    }

    @GetMapping("/v1/admin/plans")
    public PlansView plans() {
        Map<String, Map<String, BigDecimal>> plans = new LinkedHashMap<>();
        limits.plans().forEach((plan, values) -> plans.put(plan, byKey(values)));
        Map<String, SettingView> template = new LinkedHashMap<>();
        limits.template().forEach((limit, setting) -> template.put(limit.key(), SettingView.of(setting)));
        return new PlansView(plans, template, limits.changes(null, MAX_CHANGES));
    }

    /** Body: limit keys with a number or null (no limit); missing keys stay. Applies to every household on the plan. */
    @PatchMapping("/v1/admin/plans/{plan}")
    public PlansView updatePlan(@PathVariable String plan, @RequestBody JsonNode body, Principal admin) {
        Map<Limit, BigDecimal> values = new EnumMap<>(Limit.class);
        fields(body).forEach((limit, node) -> values.put(limit, value(limit, node)));
        limits.setPlanLimits(plan, values, admin.getName());
        return plans();
    }

    /** Body: limit keys with {@code {"value": number|null, "until": ISO time|null}}, or null to remove from the template. */
    @PatchMapping("/v1/admin/limit-template")
    public PlansView updateTemplate(@RequestBody JsonNode body, Principal admin) {
        limits.setTemplate(settings(body), admin.getName());
        return plans();
    }

    /**
     * One limit of a household: the effective value and its source ({@code plan} / {@code override}), the plan's value
     * and the household's override as set (also an expired one).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LimitView(String limit, BigDecimal value, String source, Instant overrideUntil, BigDecimal planValue,
                            SettingView override) {
    }

    /** What the household used, next to its limits. {@code llmSpentUsd}: this month (Polish time). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record UsageView(int recipes, int aiTotal, int aiThisMonth, int aiReserved, int aiCredits, int aiMissesToday,
                            int capturesToday, int devices, BigDecimal llmSpentUsd) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HouseholdLimitsView(UUID householdId, String plan, Instant premiumUntil, List<LimitView> limits,
                                      UsageView usage, List<AiLedger.PersonUsage> aiByPerson,
                                      List<Limits.EntitlementView> entitlements, List<Grant> grants,
                                      List<Limits.Change> changes) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Grant(UUID grantId, int amount, String source, String note, String createdBy, Instant createdAt) {
    }

    @GetMapping("/v1/admin/households/{householdId}/limits")
    public HouseholdLimitsView householdLimits(@PathVariable UUID householdId) {
        requireHousehold(householdId);
        var effective = limits.effective(householdId);
        Map<Limit, Setting> overrides = limits.overrides(householdId);
        List<LimitView> views = new ArrayList<>();
        for (Limit limit : Limit.values()) {
            var e = effective.get(limit);
            views.add(new LimitView(limit.key(), e.value(), e.source(), e.overrideUntil(), e.planValue(),
                    SettingView.of(overrides.get(limit))));
        }
        return new HouseholdLimitsView(householdId, effective.plan().plan(), effective.plan().premiumUntil(), views,
                usage(householdId), ledger.usageByPerson(householdId), limits.entitlements(householdId),
                grants(householdId), limits.changes(householdId, MAX_CHANGES));
    }

    public UsageView usage(UUID householdId) {
        var ai = ledger.usage(householdId);
        var counts = jdbc.sql("""
                        SELECT (SELECT count(*) FROM capture c WHERE c.household_id = :id
                                  AND c.received_at > now() - interval '24 hours') AS captures,
                               (SELECT count(*) FROM device_token d JOIN person u ON u.id = d.user_id
                                WHERE u.household_id = :id AND u.deleted_at IS NULL AND d.revoked_at IS NULL) AS devices""")
                .param("id", householdId).query((rs, n) -> new int[] {rs.getInt("captures"), rs.getInt("devices")})
                .single();
        return new UsageView(ledger.liveRecipes(householdId), ai.aiTotal(), ai.aiThisMonth(), ai.aiReserved(),
                ai.aiCredits(), ai.aiMissesToday(), counts[0], counts[1], budget.spent(householdId));
    }

    /** Body: limit keys with {@code {"value": number|null, "until": ISO time|null}}, or null to remove the override. */
    @PatchMapping("/v1/admin/households/{householdId}/limits")
    public HouseholdLimitsView updateHouseholdLimits(@PathVariable UUID householdId, @RequestBody JsonNode body,
                                                     Principal admin) {
        requireHousehold(householdId);
        limits.setHouseholdLimits(householdId, settings(body), admin.getName());
        return householdLimits(householdId);
    }

    /** Premium from the admin. Body (optional): {@code endsAt} (ISO time, null or missing = no end), {@code note}. */
    @PostMapping("/v1/admin/households/{householdId}/entitlements")
    @ResponseStatus(HttpStatus.CREATED)
    public HouseholdLimitsView grantPremium(@PathVariable UUID householdId, @RequestBody(required = false) JsonNode body,
                                            Principal admin) {
        requireHousehold(householdId);
        Instant endsAt = body == null ? null : instant(body.get("endsAt"), "endsAt");
        if (endsAt != null && !endsAt.isAfter(Instant.now())) {
            throw ApiException.badRequest("endsAt must be in the future");
        }
        limits.grantPremium(householdId, endsAt, note(body), admin.getName());
        return householdLimits(householdId);
    }

    @DeleteMapping("/v1/admin/households/{householdId}/entitlements/{entitlementId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokePremium(@PathVariable UUID householdId, @PathVariable UUID entitlementId) {
        limits.revokeEntitlement(householdId, entitlementId);
    }

    /** Extra AI recipes. Body: {@code amount} (1-10000), optional {@code note}. */
    @PostMapping("/v1/admin/households/{householdId}/ai-grants")
    @ResponseStatus(HttpStatus.CREATED)
    public HouseholdLimitsView grantAi(@PathVariable UUID householdId, @RequestBody JsonNode body, Principal admin) {
        requireHousehold(householdId);
        JsonNode amount = body == null ? null : body.get("amount");
        if (amount == null || !amount.isIntegralNumber() || amount.asInt() < 1 || amount.asInt() > 10000) {
            throw ApiException.badRequest("amount must be a whole number 1-10000");
        }
        ledger.grant(householdId, amount.asInt(), "admin", note(body), admin.getName());
        return householdLimits(householdId);
    }

    @GetMapping("/v1/admin/alarms")
    public List<Alarms.AlarmView> alarms() {
        return alarms.list(MAX_CHANGES);
    }

    @PostMapping("/v1/admin/alarms/{alarmId}/resolve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resolveAlarm(@PathVariable UUID alarmId) {
        alarms.resolve(alarmId);
    }

    // --- parsing ---

    private List<Grant> grants(UUID householdId) {
        return jdbc.sql("""
                        SELECT id, amount, source, note, created_by, created_at FROM ai_ledger
                        WHERE household_id = :id AND kind = 'grant' ORDER BY created_at DESC""")
                .param("id", householdId)
                .query((rs, n) -> new Grant(rs.getObject("id", UUID.class), rs.getInt("amount"), rs.getString("source"),
                        rs.getString("note"), rs.getString("created_by"),
                        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant()))
                .list();
    }

    private void requireHousehold(UUID householdId) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM household WHERE id = :id)").param("id", householdId)
                .query(Boolean.class).single()) {
            throw new NotFoundException("household " + householdId + " not found");
        }
    }

    /** Overrides or template changes: null removes, an object sets value and end. */
    static Map<Limit, Optional<Setting>> settings(JsonNode body) {
        Map<Limit, Optional<Setting>> changes = new EnumMap<>(Limit.class);
        fields(body).forEach((limit, node) -> {
            if (node.isNull()) {
                changes.put(limit, Optional.empty());
                return;
            }
            if (!node.isObject() || !node.has("value")) {
                throw ApiException.badRequest(limit.key() + " must be null or {\"value\": number|null, \"until\": time|null}");
            }
            Instant until = instant(node.get("until"), limit.key() + ".until");
            changes.put(limit, Optional.of(new Setting(value(limit, node.get("value")), until)));
        });
        return changes;
    }

    private static Map<Limit, JsonNode> fields(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw ApiException.badRequest("body must be an object");
        }
        Map<Limit, JsonNode> fields = new EnumMap<>(Limit.class);
        for (Map.Entry<String, JsonNode> field : body.properties()) {
            String key = field.getKey();
            Limit limit = Limit.ofKey(key).orElseThrow(() -> ApiException.badRequest("unknown limit '" + key
                    + "'; limits are " + java.util.Arrays.stream(Limit.values()).map(Limit::key).toList()));
            fields.put(limit, field.getValue());
        }
        return fields;
    }

    private static BigDecimal value(Limit limit, JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isNumber() || node.decimalValue().signum() < 0 || node.decimalValue().compareTo(MAX_VALUE) > 0
                || (!limit.money() && !node.isIntegralNumber())) {
            throw ApiException.badRequest(limit.key() + " must be " + (limit.money() ? "an amount" : "a whole number")
                    + " >= 0, or null for no limit");
        }
        return limit.money() ? node.decimalValue().setScale(2, RoundingMode.HALF_UP) : node.decimalValue();
    }

    private static Instant instant(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return Instant.parse(node.asString());
        } catch (DateTimeParseException | IllegalArgumentException e) {
            throw ApiException.badRequest(field + " must be an ISO-8601 time like 2027-03-31T22:00:00Z, or null");
        }
    }

    private static String note(JsonNode body) {
        JsonNode note = body == null ? null : body.get("note");
        if (note == null || note.isNull()) {
            return null;
        }
        if (!note.isString() || note.asString().length() > 500) {
            throw ApiException.badRequest("note must be text of at most 500 characters");
        }
        return note.asString().isBlank() ? null : note.asString().strip();
    }

    private static Map<String, BigDecimal> byKey(Map<Limit, BigDecimal> values) {
        Map<String, BigDecimal> byKey = new LinkedHashMap<>();
        for (Limit limit : Limit.values()) {
            byKey.put(limit.key(), values.get(limit));
        }
        return byKey;
    }
}
