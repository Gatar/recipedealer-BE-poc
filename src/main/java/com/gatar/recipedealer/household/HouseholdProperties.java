package com.gatar.recipedealer.household;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code maxHouseholds}: households that are not deleted, the default one included; {@code maxNewPerHour}: households
 * created through the API per hour, across all callers; {@code invitationTtl}: how long an invitation code works.
 * Limits of new households: the admin's template ({@link com.gatar.recipedealer.plan.Limits}).
 */
@ConfigurationProperties("recipedealer.households")
public record HouseholdProperties(@DefaultValue("20") int maxHouseholds, @DefaultValue("10") int maxNewPerHour,
                                  @DefaultValue("48h") Duration invitationTtl) {
}
