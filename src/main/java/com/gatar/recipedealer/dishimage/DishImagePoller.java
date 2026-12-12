package com.gatar.recipedealer.dishimage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the dish image rounds with the job worker (off in tests, which call {@link DishImageService#drain()}). */
@Component
@ConditionalOnProperty(name = "recipedealer.worker.enabled", havingValue = "true", matchIfMissing = true)
public class DishImagePoller {

    private static final Logger log = LoggerFactory.getLogger(DishImagePoller.class);

    private final DishImageService service;

    public DishImagePoller(DishImageService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${recipedealer.dish-images.poll-interval:1m}", initialDelayString = "45s")
    public void poll() {
        try {
            DishImageService.Round round = service.drain();
            if (round.samples() + round.named() + round.generated() > 0) {
                log.info("Dish images: {} sample keys, {} recipes named, {} images generated", round.samples(),
                        round.named(), round.generated());
            }
        } catch (RuntimeException e) {
            log.error("Dish image round failed", e);
        }
    }
}
