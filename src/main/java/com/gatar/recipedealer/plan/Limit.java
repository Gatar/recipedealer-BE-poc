package com.gatar.recipedealer.plan;

import java.util.Arrays;
import java.util.Optional;

/**
 * The limits a plan, a household override or the template for new households can set (V26). {@code column} is the
 * name in the database, {@code key} the name in the API. A null value means no limit.
 */
public enum Limit {
    /** Live recipes. */
    RECIPES("recipes", "recipes"),
    /** AI recipes in total (deleting a recipe frees nothing). */
    AI_TOTAL("ai_total", "aiTotal"),
    /** AI recipes per calendar month, Polish time. */
    AI_MONTHLY("ai_monthly", "aiMonthly"),
    /** Captures in the last 24 h (enforced from stage 2). */
    CAPTURES_PER_DAY("captures_per_day", "capturesPerDay"),
    /** AI readings that found no recipe in the last 24 h. */
    MISSES_PER_DAY("misses_per_day", "aiMissesPerDay"),
    /** Working devices (enforced from stage 4). */
    DEVICES("devices", "devices"),
    /** Hidden monthly cost fuse of the household, USD, Polish month. */
    LLM_BUDGET_USD("llm_budget_usd", "llmBudgetUsd");

    private final String column;
    private final String key;

    Limit(String column, String key) {
        this.column = column;
        this.key = key;
    }

    public String column() {
        return column;
    }

    public String key() {
        return key;
    }

    /** Whether the value is an amount of money (two decimals) rather than a count. */
    public boolean money() {
        return this == LLM_BUDGET_USD;
    }

    /** A value as the API shows it: counts without decimals, money with two; null stays null (no limit). */
    public java.math.BigDecimal normalize(java.math.BigDecimal value) {
        return value == null ? null : value.setScale(money() ? 2 : 0, java.math.RoundingMode.HALF_UP);
    }

    public static Limit ofColumn(String column) {
        return Arrays.stream(values()).filter(l -> l.column.equals(column)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown limit " + column));
    }

    public static Optional<Limit> ofKey(String key) {
        return Arrays.stream(values()).filter(l -> l.key.equals(key)).findFirst();
    }
}
