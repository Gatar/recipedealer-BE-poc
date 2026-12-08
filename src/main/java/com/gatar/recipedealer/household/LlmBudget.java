package com.gatar.recipedealer.household;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.plan.Limits;

/**
 * Hidden monthly cost fuse of a household (limit {@code llm_budget_usd} of its plan or override, null = no limit;
 * {@link Limits}). Spending is the cost of the household's Claude extraction runs (admin comparisons excluded),
 * taggings, translations and speech-to-text calls ({@code transcription}) since the start of the current calendar month
 * (Polish time, database clock); only this household's spending counts, never the sum of a plan. A call starts only
 * while spending is below the fuse, so the last call of a month may go a little over it.
 */
@Component
public class LlmBudget {

    private static final String MONTH = Limits.MONTH_START;

    private final JdbcClient jdbc;
    private final Limits limits;

    public LlmBudget(JdbcClient jdbc, Limits limits) {
        this.jdbc = jdbc;
        this.limits = limits;
    }

    /** USD spent this month. */
    public BigDecimal spent(UUID householdId) {
        return jdbc.sql("""
                        SELECT coalesce((SELECT sum(r.cost_usd) FROM processing_run r JOIN capture c ON c.id = r.capture_id
                                         WHERE c.household_id = :household AND r.purpose <> 'comparison'
                                           AND r.started_at >= %1$s), 0)
                             + coalesce((SELECT sum(t.cost_usd) FROM auto_tagging t JOIN capture c ON c.id = t.capture_id
                                         WHERE c.household_id = :household AND t.created_at >= %1$s), 0)
                             + coalesce((SELECT sum(t.cost_usd) FROM auto_translation t JOIN capture c ON c.id = t.capture_id
                                         WHERE c.household_id = :household AND t.created_at >= %1$s), 0)
                             + coalesce((SELECT sum(t.cost_usd) FROM transcription t
                                         WHERE t.household_id = :household AND t.created_at >= %1$s), 0)"""
                        .formatted(MONTH))
                .param("household", householdId).query(BigDecimal.class).single();
    }

    /** The household's monthly budget in USD, or null for no limit. */
    public BigDecimal budget(UUID householdId) {
        return limits.effective(householdId).value(Limit.LLM_BUDGET_USD);
    }

    /** Whether the household may not start another Claude call this month. */
    public boolean exhausted(UUID householdId) {
        BigDecimal budget = budget(householdId);
        return budget != null && spent(householdId).compareTo(budget) >= 0;
    }

    public boolean exhaustedForCapture(UUID captureId) {
        return exhausted(jdbc.sql("SELECT household_id FROM capture WHERE id = :id").param("id", captureId)
                .query(UUID.class).single());
    }
}
