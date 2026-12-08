package com.gatar.recipedealer.plan;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * Plans and the limits of a household. Every limit check asks {@link #effective}: the household's override while it
 * has one that has not expired, else the value of the household's plan. The plan is {@code premium} while an active
 * entitlement covers now, else {@code free}. The admin edits plans, overrides and the template for new households
 * without a deployment; every change is recorded in {@code limit_change}.
 */
@Component
public class Limits {

    public static final String FREE = "free";
    public static final String PREMIUM = "premium";
    public static final List<String> PLANS = List.of(FREE, PREMIUM);

    /** Start of the current calendar month, Polish time (one month boundary for every AI counter and the fuse). */
    public static final String MONTH_START =
            "(date_trunc('month', now() AT TIME ZONE 'Europe/Warsaw') AT TIME ZONE 'Europe/Warsaw')";

    private static final String PLAN_OF = """
            (CASE WHEN EXISTS (SELECT 1 FROM entitlement e WHERE e.household_id = :household AND e.state = 'active'
                                 AND e.starts_at <= now() AND (e.ends_at IS NULL OR e.ends_at > now()))
                  THEN 'premium' ELSE 'free' END)""";

    private final JdbcClient jdbc;

    public Limits(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code premiumUntil}: the end of the premium period; null for free or for premium without an end. */
    public record PlanState(String plan, Instant premiumUntil) {
    }

    /**
     * One effective limit: {@code value} null = no limit; {@code source} {@code plan} or {@code override};
     * {@code overrideUntil} the end of the override (null: none or no end).
     */
    public record Effective(Limit limit, BigDecimal value, String source, Instant overrideUntil, BigDecimal planValue) {

        /** The limit as a whole number (counts), or null for no limit. */
        public Long count() {
            return value == null ? null : value.longValue();
        }
    }

    public record HouseholdLimits(PlanState plan, Map<Limit, Effective> limits) {

        public Effective get(Limit limit) {
            return limits.get(limit);
        }

        public Long count(Limit limit) {
            return limits.get(limit).count();
        }

        public BigDecimal value(Limit limit) {
            return limits.get(limit).value();
        }
    }

    /** A setting of an override or of the template: {@code value} null = no limit; {@code until} null = no end. */
    public record Setting(BigDecimal value, Instant until) {
    }

    public PlanState plan(UUID householdId) {
        return jdbc.sql("""
                        SELECT %s AS plan,
                               (SELECT CASE WHEN bool_or(e.ends_at IS NULL) THEN NULL ELSE max(e.ends_at) END
                                FROM entitlement e WHERE e.household_id = :household AND e.state = 'active'
                                  AND e.starts_at <= now() AND (e.ends_at IS NULL OR e.ends_at > now())) AS until"""
                        .formatted(PLAN_OF))
                .param("household", householdId)
                .query((rs, n) -> new PlanState(rs.getString("plan"), Jdbc.instant(rs, "until")))
                .single();
    }

    public HouseholdLimits effective(UUID householdId) {
        PlanState plan = plan(householdId);
        Map<Limit, Effective> limits = new EnumMap<>(Limit.class);
        jdbc.sql("""
                        SELECT pl.name, pl.value AS plan_value, hl.value AS override_value, hl.valid_until,
                               (hl.household_id IS NOT NULL AND (hl.valid_until IS NULL OR hl.valid_until > now())) AS overridden
                        FROM plan_limit pl
                        LEFT JOIN household_limit hl ON hl.household_id = :household AND hl.name = pl.name
                        WHERE pl.plan = :plan""")
                .param("household", householdId).param("plan", plan.plan())
                .query((rs, n) -> {
                    Limit limit = Limit.ofColumn(rs.getString("name"));
                    boolean overridden = rs.getBoolean("overridden");
                    BigDecimal planValue = limit.normalize(rs.getBigDecimal("plan_value"));
                    return new Effective(limit, overridden ? limit.normalize(rs.getBigDecimal("override_value")) : planValue,
                            overridden ? "override" : "plan", overridden ? Jdbc.instant(rs, "valid_until") : null,
                            planValue);
                })
                .list()
                .forEach(effective -> limits.put(effective.limit(), effective));
        return new HouseholdLimits(plan, limits);
    }

    /** Values of every plan. */
    public Map<String, Map<Limit, BigDecimal>> plans() {
        Map<String, Map<Limit, BigDecimal>> plans = new java.util.LinkedHashMap<>();
        PLANS.forEach(plan -> plans.put(plan, new EnumMap<>(Limit.class)));
        jdbc.sql("SELECT plan, name, value FROM plan_limit").query((rs, n) -> {
            Limit limit = Limit.ofColumn(rs.getString("name"));
            plans.get(rs.getString("plan")).put(limit, limit.normalize(rs.getBigDecimal("value")));
            return null;
        }).list();
        return plans;
    }

    /** A household's overrides, also expired ones (the admin sees them until they are cleared). */
    public Map<Limit, Setting> overrides(UUID householdId) {
        return settings("SELECT name, value, valid_until FROM household_limit WHERE household_id = :household",
                householdId);
    }

    public Map<Limit, Setting> template() {
        return settings("SELECT name, value, valid_until FROM new_household_limit", null);
    }

    private Map<Limit, Setting> settings(String sql, UUID householdId) {
        Map<Limit, Setting> settings = new EnumMap<>(Limit.class);
        var statement = jdbc.sql(sql);
        if (householdId != null) {
            statement = statement.param("household", householdId);
        }
        statement.query((rs, n) -> {
            Limit limit = Limit.ofColumn(rs.getString("name"));
            settings.put(limit, new Setting(limit.normalize(rs.getBigDecimal("value")), Jdbc.instant(rs, "valid_until")));
            return null;
        }).list();
        return settings;
    }

    // --- admin changes ---

    /** Sets values of a plan (null = no limit); the change applies at once to every household on the plan. */
    @Transactional
    public void setPlanLimits(String plan, Map<Limit, BigDecimal> values, String changedBy) {
        if (!PLANS.contains(plan)) {
            throw ApiException.badRequest("unknown plan '" + plan + "'");
        }
        Map<Limit, BigDecimal> current = plans().get(plan);
        values.forEach((limit, value) -> {
            BigDecimal old = current.get(limit);
            if (same(old, value)) {
                return;
            }
            jdbc.sql("UPDATE plan_limit SET value = :value WHERE plan = :plan AND name = :name")
                    .param("value", value).param("plan", plan).param("name", limit.column()).update();
            record("plan", plan, null, limit, text(Optional.of(new Setting(old, null))),
                    text(Optional.of(new Setting(value, null))), null, null, changedBy);
        });
    }

    /**
     * Changes a household's overrides: an empty optional removes the override (the plan value applies again). The
     * household row is locked, like every change of what a household may do.
     */
    @Transactional
    public void setHouseholdLimits(UUID householdId, Map<Limit, Optional<Setting>> changes, String changedBy) {
        jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", householdId).query().listOfRows();
        Map<Limit, Setting> current = overrides(householdId);
        changes.forEach((limit, change) -> {
            Optional<Setting> old = Optional.ofNullable(current.get(limit));
            if (sameSetting(old, change)) {
                return;
            }
            if (change.isPresent()) {
                jdbc.sql("""
                                INSERT INTO household_limit (household_id, name, value, valid_until)
                                VALUES (:household, :name, :value, :until)
                                ON CONFLICT (household_id, name) DO UPDATE SET value = :value, valid_until = :until""")
                        .param("household", householdId).param("name", limit.column())
                        .param("value", change.get().value()).param("until", Jdbc.timestamp(change.get().until()))
                        .update();
            } else {
                jdbc.sql("DELETE FROM household_limit WHERE household_id = :household AND name = :name")
                        .param("household", householdId).param("name", limit.column()).update();
            }
            record("household", null, householdId, limit, text(old), text(change),
                    old.map(Setting::until).orElse(null), change.map(Setting::until).orElse(null), changedBy);
        });
    }

    /** Changes the template for new households; households that exist keep their overrides. */
    @Transactional
    public void setTemplate(Map<Limit, Optional<Setting>> changes, String changedBy) {
        Map<Limit, Setting> current = template();
        changes.forEach((limit, change) -> {
            Optional<Setting> old = Optional.ofNullable(current.get(limit));
            if (sameSetting(old, change)) {
                return;
            }
            if (change.isPresent()) {
                jdbc.sql("""
                                INSERT INTO new_household_limit (name, value, valid_until) VALUES (:name, :value, :until)
                                ON CONFLICT (name) DO UPDATE SET value = :value, valid_until = :until""")
                        .param("name", limit.column()).param("value", change.get().value())
                        .param("until", Jdbc.timestamp(change.get().until())).update();
            } else {
                jdbc.sql("DELETE FROM new_household_limit WHERE name = :name").param("name", limit.column()).update();
            }
            record("template", null, null, limit, text(old), text(change), old.map(Setting::until).orElse(null),
                    change.map(Setting::until).orElse(null), changedBy);
        });
    }

    /** Copies the template into a household that is being created (in the transaction that creates it). */
    @Transactional
    public void applyTemplate(UUID householdId) {
        jdbc.sql("""
                        INSERT INTO household_limit (household_id, name, value, valid_until)
                        SELECT :household, name, value, valid_until FROM new_household_limit""")
                .param("household", householdId).update();
    }

    // --- entitlements ---

    public record EntitlementView(UUID entitlementId, String plan, String source, Instant startsAt, Instant endsAt,
                                  String state, String note, String createdBy, Instant createdAt) {
    }

    public List<EntitlementView> entitlements(UUID householdId) {
        return jdbc.sql("""
                        SELECT id, plan, source, starts_at, ends_at, state, note, created_by, created_at FROM entitlement
                        WHERE household_id = :household ORDER BY created_at DESC""")
                .param("household", householdId)
                .query((rs, n) -> new EntitlementView(Jdbc.uuid(rs, "id"), rs.getString("plan"),
                        rs.getString("source"), Jdbc.instant(rs, "starts_at"), Jdbc.instant(rs, "ends_at"),
                        rs.getString("state"), rs.getString("note"), rs.getString("created_by"),
                        Jdbc.instant(rs, "created_at")))
                .list();
    }

    /** Premium from the admin (e.g. a tester until the end of the test); {@code endsAt} null = no end. */
    @Transactional
    public UUID grantPremium(UUID householdId, Instant endsAt, String note, String createdBy) {
        UUID id = Ids.newId();
        jdbc.sql("""
                        INSERT INTO entitlement (id, household_id, plan, source, ends_at, note, created_by)
                        VALUES (:id, :household, 'premium', 'admin', :endsAt, :note, :createdBy)""")
                .param("id", id).param("household", householdId).param("endsAt", Jdbc.timestamp(endsAt))
                .param("note", note).param("createdBy", createdBy).update();
        return id;
    }

    /** Revokes an entitlement the admin gave; Google Play ones follow Google Play (stage 9). */
    @Transactional
    public void revokeEntitlement(UUID householdId, UUID entitlementId) {
        int updated = jdbc.sql("""
                        UPDATE entitlement SET state = 'revoked'
                        WHERE id = :id AND household_id = :household AND source <> 'play' AND state = 'active'""")
                .param("id", entitlementId).param("household", householdId).update();
        if (updated == 0) {
            throw new com.gatar.recipedealer.web.NotFoundException("active entitlement " + entitlementId + " not found");
        }
    }

    // --- history ---

    /** Values as text: null = not set (plan value), {@code unlimited}, or the number. */
    public record Change(UUID changeId, String scope, String plan, UUID householdId, String limit, String oldValue,
                         String newValue, Instant oldUntil, Instant newUntil, String changedBy, Instant changedAt) {
    }

    /** The newest changes of a household (householdId given), or of plans and the template (null). */
    public List<Change> changes(UUID householdId, int max) {
        return jdbc.sql("""
                        SELECT * FROM limit_change
                        WHERE (CAST(:household AS uuid) IS NULL AND scope IN ('plan', 'template')) OR household_id = :household
                        ORDER BY changed_at DESC, id DESC LIMIT :max""")
                .param("household", householdId).param("max", max)
                .query((rs, n) -> new Change(Jdbc.uuid(rs, "id"), rs.getString("scope"), rs.getString("plan"),
                        Jdbc.uuid(rs, "household_id"), Limit.ofColumn(rs.getString("name")).key(),
                        rs.getString("old_value"), rs.getString("new_value"), Jdbc.instant(rs, "old_until"),
                        Jdbc.instant(rs, "new_until"), rs.getString("changed_by"), Jdbc.instant(rs, "changed_at")))
                .list();
    }

    private void record(String scope, String plan, UUID householdId, Limit limit, String oldValue, String newValue,
                        Instant oldUntil, Instant newUntil, String changedBy) {
        jdbc.sql("""
                        INSERT INTO limit_change (id, scope, plan, household_id, name, old_value, new_value, old_until,
                                                  new_until, changed_by)
                        VALUES (:id, :scope, :plan, :household, :name, :oldValue, :newValue, :oldUntil, :newUntil, :by)""")
                .param("id", Ids.newId()).param("scope", scope).param("plan", plan).param("household", householdId)
                .param("name", limit.column()).param("oldValue", oldValue).param("newValue", newValue)
                .param("oldUntil", Jdbc.timestamp(oldUntil)).param("newUntil", Jdbc.timestamp(newUntil))
                .param("by", changedBy).update();
    }

    private static String text(Optional<Setting> setting) {
        return setting.map(s -> s.value() == null ? "unlimited" : s.value().stripTrailingZeros().toPlainString())
                .orElse(null);
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    private static boolean sameSetting(Optional<Setting> a, Optional<Setting> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return a.isEmpty() && b.isEmpty();
        }
        return same(a.get().value(), b.get().value()) && java.util.Objects.equals(a.get().until(), b.get().until());
    }
}
