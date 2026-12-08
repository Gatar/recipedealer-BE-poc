package com.gatar.recipedealer.photo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Nightly removal of photos that are not current ({@link PhotoService#sweep}) and of the phone's originals of decided
 * captures ({@link OriginalsCleanup}); runs with the job worker, tests call them directly. At night, so it does not
 * race with people editing; the purge of deleted recipes also runs the photo sweep.
 */
@Component
@ConditionalOnProperty(name = "recipedealer.worker.enabled", havingValue = "true", matchIfMissing = true)
public class PhotoCleanupPoller {

    private final PhotoService photos;
    private final OriginalsCleanup originals;

    public PhotoCleanupPoller(PhotoService photos, OriginalsCleanup originals) {
        this.photos = photos;
        this.originals = originals;
    }

    @Scheduled(cron = "${recipedealer.photos.cleanup-cron:0 30 4 * * *}")
    public void cleanup() {
        photos.sweep();
        originals.sweep();
    }
}
