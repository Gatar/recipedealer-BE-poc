package com.gatar.recipedealer.plan;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.household.LlmBudget;

/**
 * The AI ledger of a household ({@code ai_ledger}, V26). An AI recipe is one capture an AI step read and whose applied
 * recipe came from AI, counted once whatever retries and re-reads happen.
 * <p>
 * Before the first AI step of a capture {@link #reserve} checks the limits with the household row locked and writes a
 * {@code reserved} usage, so 30 captures processed at once at 9 of 10 give exactly one AI recipe; reserved usages count
 * towards the limits. An applied AI result makes it {@code used} ({@link #markUsed}); an error or "no recipe" removes it
 * ({@link #release}; "no recipe" also records a miss).
 * <p>
 * The plan's allowance: total AI recipes below {@code ai_total} and this month's below {@code ai_monthly} (null = no
 * limit), counting usages the plan covered; beyond it a usage is covered by a credit (grants minus usages credits
 * covered).
 */
@Component
public class AiLedger {

    /** Why a capture may not start an AI step now. */
    public enum Gate {
        OK,
        /** The household's live recipes plus captures being read by AI reach the recipe limit. */
        RECIPE_LIMIT,
        /** Neither the plan's allowance nor credits cover another AI recipe. */
        AI_LIMIT,
        /** Too many AI readings without a recipe in the last 24 h. */
        MISS_LIMIT,
        /** The household's monthly cost fuse is used up. */
        BUDGET;

        public boolean blocked() {
            return this != OK;
        }
    }

    /** Counters for the household view and the admin dashboard. */
    public record Usage(int aiTotal, int aiThisMonth, int aiReserved, int aiCredits, int aiMissesToday) {
    }

    public record PersonUsage(UUID personId, String name, int aiThisMonth, int aiTotal) {
    }

    private final JdbcClient jdbc;
    private final Limits limits;
    private final LlmBudget budget;
    private final FreeAiTrace trace;

    public AiLedger(JdbcClient jdbc, Limits limits, LlmBudget budget, FreeAiTrace trace) {
        this.jdbc = jdbc;
        this.limits = limits;
        this.budget = budget;
        this.trace = trace;
    }

    /**
     * Before an AI step of a capture (not admin comparisons): OK and a {@code reserved} usage unless the capture already
     * has one; otherwise why not. The cost fuse is checked at every step. Locks the household row.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Gate reserve(UUID captureId) {
        return gate(captureId, true);
    }

    /** Like {@link #reserve} without writing anything. Locks the household row. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Gate check(UUID captureId) {
        return gate(captureId, false);
    }

    private Gate gate(UUID captureId, boolean reserve) {
        var capture = jdbc.sql("SELECT household_id, user_id FROM capture WHERE id = :id").param("id", captureId)
                .query((rs, n) -> new UUID[] {rs.getObject("household_id", UUID.class), rs.getObject("user_id", UUID.class)})
                .single();
        UUID householdId = capture[0];
        jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", householdId).query().listOfRows();
        if (budget.exhausted(householdId)) {
            return Gate.BUDGET;
        }
        boolean counted = jdbc.sql("SELECT EXISTS (SELECT 1 FROM ai_ledger WHERE kind = 'usage' AND capture_id = :id)")
                .param("id", captureId).query(Boolean.class).single();
        if (counted) {
            return Gate.OK;
        }
        var effective = limits.effective(householdId);
        Long recipes = effective.count(Limit.RECIPES);
        if (recipes != null && liveRecipes(householdId) + reserved(householdId) >= recipes && !applied(captureId)) {
            return Gate.RECIPE_LIMIT;
        }
        Long misses = effective.count(Limit.MISSES_PER_DAY);
        if (misses != null && missesToday(householdId) >= misses) {
            return Gate.MISS_LIMIT;
        }
        String coveredBy;
        if (withinPlan(householdId, effective.count(Limit.AI_TOTAL), effective.count(Limit.AI_MONTHLY))) {
            coveredBy = "plan";
        } else if (credits(householdId) > 0) {
            coveredBy = "credit";
        } else {
            return Gate.AI_LIMIT;
        }
        if (reserve) {
            jdbc.sql("""
                            INSERT INTO ai_ledger (id, household_id, kind, state, covered_by, capture_id, user_id)
                            VALUES (:id, :household, 'usage', 'reserved', :coveredBy, :capture, :user)""")
                    .param("id", Ids.newId()).param("household", householdId).param("coveredBy", coveredBy)
                    .param("capture", captureId).param("user", capture[1]).update();
        }
        return Gate.OK;
    }

    /** The capture already made or updated a recipe: reading it again makes no new recipe. */
    private boolean applied(UUID captureId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM capture_resolution WHERE capture_id = :id AND applied_at IS NOT NULL)
                            OR EXISTS (SELECT 1 FROM recipe_revision WHERE capture_id = :id
                                           OR run_id IN (SELECT id FROM processing_run WHERE capture_id = :id))
                            OR EXISTS (SELECT 1 FROM recipe_key WHERE capture_id = :id)""")
                .param("id", captureId).query(Boolean.class).single();
    }

    /** The plan's total counts the free AI recipes the owner's logins used in earlier households too (§1). */
    private boolean withinPlan(UUID householdId, Long total, Long monthly) {
        if (total != null && count("kind = 'usage' AND covered_by = 'plan'", householdId) + carried(householdId) >= total) {
            return false;
        }
        return monthly == null
                || count("kind = 'usage' AND covered_by = 'plan' AND created_at >= " + Limits.MONTH_START, householdId) < monthly;
    }

    /** The capture's AI result was applied: its usage counts for good. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void markUsed(UUID captureId) {
        var used = jdbc.sql("""
                        UPDATE ai_ledger SET state = 'used', used_at = now()
                        WHERE kind = 'usage' AND capture_id = :id AND state = 'reserved'
                        RETURNING household_id, covered_by""")
                .param("id", captureId)
                .query((rs, n) -> new Object[] {rs.getObject("household_id", UUID.class), rs.getString("covered_by")})
                .optional();
        if (used.isPresent() && "plan".equals(used.get()[1])
                && Limits.FREE.equals(limits.effective((UUID) used.get()[0]).plan().plan())) {
            trace.record((UUID) used.get()[0]);
        }
    }

    private int carried(UUID householdId) {
        return jdbc.sql("SELECT free_ai_carried FROM household WHERE id = :id").param("id", householdId)
                .query(Integer.class).optional().orElse(0);
    }

    /** Removes the capture's reservation (an error, or AI found nothing); a used usage stays. True if one was removed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean release(UUID captureId) {
        return jdbc.sql("DELETE FROM ai_ledger WHERE kind = 'usage' AND capture_id = :id AND state = 'reserved'")
                .param("id", captureId).update() > 0;
    }

    /** AI read the capture and found no recipe: the reservation goes and a miss counts towards the daily limit. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordMiss(UUID captureId) {
        if (release(captureId)) {
            jdbc.sql("""
                            INSERT INTO ai_ledger (id, household_id, kind, capture_id, user_id)
                            SELECT :id, household_id, 'miss', id, user_id FROM capture WHERE id = :capture""")
                    .param("id", Ids.newId()).param("capture", captureId).update();
        }
    }

    /** + amount AI recipes for a household. */
    @Transactional
    public UUID grant(UUID householdId, int amount, String source, String note, String createdBy) {
        UUID id = Ids.newId();
        jdbc.sql("""
                        INSERT INTO ai_ledger (id, household_id, kind, amount, source, note, created_by)
                        VALUES (:id, :household, 'grant', :amount, :source, :note, :createdBy)""")
                .param("id", id).param("household", householdId).param("amount", amount).param("source", source)
                .param("note", note).param("createdBy", createdBy).update();
        return id;
    }

    public Usage usage(UUID householdId) {
        return new Usage(count("kind = 'usage'", householdId),
                count("kind = 'usage' AND created_at >= " + Limits.MONTH_START, householdId),
                reserved(householdId), Math.max(0, credits(householdId)), missesToday(householdId));
    }

    /** AI recipes per person of the household (persons with none are left out; a removed person has no name). */
    public List<PersonUsage> usageByPerson(UUID householdId) {
        return jdbc.sql("""
                        SELECT l.user_id, u.name,
                               count(*) FILTER (WHERE l.created_at >= %s) AS month, count(*) AS total
                        FROM ai_ledger l LEFT JOIN person u ON u.id = l.user_id
                        WHERE l.household_id = :household AND l.kind = 'usage'
                        GROUP BY l.user_id, u.name ORDER BY month DESC, total DESC""".formatted(Limits.MONTH_START))
                .param("household", householdId)
                .query((rs, n) -> new PersonUsage(rs.getObject("user_id", UUID.class), rs.getString("name"),
                        rs.getInt("month"), rs.getInt("total")))
                .list();
    }

    public int liveRecipes(UUID householdId) {
        return jdbc.sql("""
                        SELECT count(*) FROM recipe
                        WHERE household_id = :household AND deleted_at IS NULL AND merged_into IS NULL
                          AND sample_pack IS NULL""")
                .param("household", householdId).query(Integer.class).single();
    }

    private int reserved(UUID householdId) {
        return count("kind = 'usage' AND state = 'reserved'", householdId);
    }

    private int missesToday(UUID householdId) {
        return count("kind = 'miss' AND created_at > now() - interval '24 hours'", householdId);
    }

    private int credits(UUID householdId) {
        return jdbc.sql("""
                        SELECT coalesce(sum(amount) FILTER (WHERE kind = 'grant'), 0)
                             - count(*) FILTER (WHERE kind = 'usage' AND covered_by = 'credit')
                        FROM ai_ledger WHERE household_id = :household""")
                .param("household", householdId).query(Integer.class).single();
    }

    private int count(String condition, UUID householdId) {
        return jdbc.sql("SELECT count(*) FROM ai_ledger WHERE household_id = :household AND " + condition)
                .param("household", householdId).query(Integer.class).single();
    }
}
