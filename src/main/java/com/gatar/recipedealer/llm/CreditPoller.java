package com.gatar.recipedealer.llm;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * While the credit alarm is open, tries a minimal request every 15 minutes: nobody may upload anything after a top-up,
 * and the alarm must still end (or send its reminder). Sends nothing to Claude without an open alarm.
 */
@Component
@ConditionalOnProperty(name = "recipedealer.worker.enabled", havingValue = "true", matchIfMissing = true)
public class CreditPoller {

    private final ClaudeClient client;
    private final CreditAlarm alarm;
    private final LlmProperties properties;

    public CreditPoller(ClaudeClient client, CreditAlarm alarm, LlmProperties properties) {
        this.client = client;
        this.alarm = alarm;
        this.properties = properties;
    }

    @Scheduled(initialDelayString = "${recipedealer.alarms.credit-initial-delay:2m}",
            fixedDelayString = "${recipedealer.alarms.credit-interval:15m}")
    public void poll() {
        if (!properties.enabled() || properties.steps().isEmpty() || !alarm.open()) {
            return;
        }
        try {
            client.ping(properties.steps().getFirst().model());
        } catch (LlmException e) {
            // still failing: the monitoring client told the alarm
        }
    }
}
