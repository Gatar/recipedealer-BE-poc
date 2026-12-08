package com.gatar.recipedealer.processing;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Every few minutes: hanging AI reservations, then captures waiting for a household limit ({@link WaitingCaptures}). */
@Component
@ConditionalOnProperty(name = "recipedealer.worker.enabled", havingValue = "true", matchIfMissing = true)
public class LimitPoller {

    private final WaitingCaptures waiting;

    public LimitPoller(WaitingCaptures waiting) {
        this.waiting = waiting;
    }

    @Scheduled(initialDelayString = "${recipedealer.limits.initial-delay:1m}",
            fixedDelayString = "${recipedealer.limits.interval:5m}")
    public void run() {
        waiting.sweepReservations();
        waiting.resume();
    }
}
