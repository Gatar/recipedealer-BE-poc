package com.gatar.recipedealer.plan;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Alarms sent by e-mail ({@code recipedealer.alarms}, today only the used-up Anthropic credit).
 *
 * @param mailTo the admin's address; empty: alarms are only in the dashboard and the log
 */
@ConfigurationProperties("recipedealer.alarms")
public record AlarmProperties(String mailTo) {

    public boolean mailConfigured() {
        return mailTo != null && !mailTo.isBlank();
    }
}
