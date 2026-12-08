package com.gatar.recipedealer;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.gatar.recipedealer.plan.Limit;

/** Household limit overrides for tests (V26: {@code household_limit}); value null = no limit. */
public final class TestLimits {

    private TestLimits() {
    }

    public static void set(JdbcClient jdbc, UUID householdId, Limit limit, Number value) {
        jdbc.sql("""
                        INSERT INTO household_limit (household_id, name, value) VALUES (:household, :name, :value)
                        ON CONFLICT (household_id, name) DO UPDATE SET value = :value, valid_until = NULL""")
                .param("household", householdId).param("name", limit.column())
                .param("value", value == null ? null : new BigDecimal(value.toString())).update();
    }

    public static void unset(JdbcClient jdbc, UUID householdId, Limit limit) {
        jdbc.sql("DELETE FROM household_limit WHERE household_id = :household AND name = :name")
                .param("household", householdId).param("name", limit.column()).update();
    }

    /** No limit at all, like the default household. */
    public static void unlimited(JdbcClient jdbc, UUID householdId) {
        for (Limit limit : Limit.values()) {
            set(jdbc, householdId, limit, null);
        }
    }

    /** A new household with the given name and no overrides (the free plan alone). */
    public static UUID household(JdbcClient jdbc, String name) {
        UUID id = com.gatar.recipedealer.common.Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, :name)").param("id", id).param("name", name).update();
        return id;
    }
}
