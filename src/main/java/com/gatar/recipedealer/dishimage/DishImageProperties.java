package com.gatar.recipedealer.dishimage;

import java.math.BigDecimal;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Default dish images: a sketch for recipes without any photo, one per dish key, shared by all households.
 * {@code enabled} switches the background naming and generation; the starter catalog is imported regardless.
 */
@ConfigurationProperties("recipedealer.dish-images")
public record DishImageProperties(
        @DefaultValue("false") boolean enabled,
        String apiKey,
        @DefaultValue("https://api.eu.bfl.ai") String baseUrl,
        @DefaultValue("flux-2-klein-9b") String model,
        @DefaultValue("1024") int width,
        @DefaultValue("768") int height,
        @DefaultValue("0.01") BigDecimal usdPerCredit,
        @DefaultValue("claude-haiku-5-5") String namingModel,
        @DefaultValue("low") String namingEffort,
        @DefaultValue("15m") Duration delay,
        @DefaultValue("1m") Duration pollInterval,
        @DefaultValue("20") int namingBatch,
        @DefaultValue("10") int imageBatch,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("1m") Duration retryBase,
        @DefaultValue("120s") Duration generationTimeout,
        @DefaultValue("2.00") BigDecimal maxUsdPerDay,
        @DefaultValue("20.00") BigDecimal maxUsdPerMonth,
        @DefaultValue("200") int namingsPerHouseholdMonth,
        @DefaultValue("30") int newKeysPerHouseholdMonth,
        @DefaultValue("contact@recipedealer.com") String reportMailTo) {

    /** Naming and generation run only with the switch on and a FLUX key (names without images make no sense). */
    public boolean active() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }
}
