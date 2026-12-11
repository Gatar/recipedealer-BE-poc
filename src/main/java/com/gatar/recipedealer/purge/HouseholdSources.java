package com.gatar.recipedealer.purge;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.gatar.recipedealer.capture.CaptureDeletionService;
import com.gatar.recipedealer.blob.BlobJanitor;
import com.gatar.recipedealer.photo.OriginalsCleanup;

/**
 * The sources of a household (docs/accounts-simplification.md §8): when it is deleted, its originals (photos, PDFs,
 * screenshots from the phone; a thumbnail stays as a WebP recipe photo) and the captures that never became a recipe
 * go at once, while recipes, revisions, tags and recipe photos wait for the restore period. "Zacznij od nowa" deletes
 * the captures that never became a recipe of a restored household ({@link #deleteUnapplied}); the others go with the
 * purge of their recipes. A capture whose job is running is skipped and tried again on the next pass.
 */
@Service
public class HouseholdSources {

    private static final Logger log = LoggerFactory.getLogger(HouseholdSources.class);

    private final JdbcClient jdbc;
    private final CaptureDeletionService captures;
    private final OriginalsCleanup originals;
    private final BlobJanitor janitor;
    private final TransactionTemplate tx;

    public HouseholdSources(JdbcClient jdbc, CaptureDeletionService captures, OriginalsCleanup originals,
                            BlobJanitor janitor, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.captures = captures;
        this.originals = originals;
        this.janitor = janitor;
        // its own transaction: also called after the commit of a restore
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Strips up to {@code limit} deleted households that can still be restored; returns how many were finished. */
    public int stripDeleted(int limit) {
        int done = 0;
        for (UUID household : jdbc.sql("""
                        SELECT id FROM household
                        WHERE deleted_at IS NOT NULL AND sources_removed_at IS NULL AND purge_after > now()
                        ORDER BY deleted_at LIMIT :limit""")
                .param("limit", limit).query(UUID.class).list()) {
            done += strip(household) ? 1 : 0;
        }
        return done;
    }

    /** Removes the sources of a deleted household; false while a job of one of its captures is running. */
    public boolean strip(UUID householdId) {
        boolean complete = true;
        int deleted = 0;
        int stripped = 0;
        for (UUID capture : captureIds(householdId)) {
            if (running(capture)) {
                complete = false;
            } else if (applied(capture)) {
                try {
                    stripped += originals.removeNow(capture) != null ? 1 : 0;
                } catch (IOException | RuntimeException e) {
                    log.warn("Could not remove the originals of capture {} of deleted household {}", capture,
                            householdId, e);
                }
            } else if (deleteUnappliedCapture(capture)) {
                deleted++;
            } else {
                complete = false;
            }
        }
        if (complete) {
            jdbc.sql("UPDATE household SET sources_removed_at = now() WHERE id = :id AND deleted_at IS NOT NULL")
                    .param("id", householdId).update();
        }
        if (deleted + stripped > 0) {
            log.info("Deleted household {}: removed {} capture(s) without a recipe and the originals of {}",
                    householdId, deleted, stripped);
        }
        return complete;
    }

    /** "Zacznij od nowa": the captures of the household that never became a recipe; returns how many went. */
    public int deleteUnapplied(UUID householdId) {
        int deleted = 0;
        for (UUID capture : captureIds(householdId)) {
            if (!running(capture) && !applied(capture) && deleteUnappliedCapture(capture)) {
                deleted++;
            }
        }
        return deleted;
    }

    private List<UUID> captureIds(UUID householdId) {
        return jdbc.sql("SELECT id FROM capture WHERE household_id = :id ORDER BY id").param("id", householdId)
                .query(UUID.class).list();
    }

    private boolean running(UUID captureId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM job WHERE capture_id = :id AND status = 'running')")
                .param("id", captureId).query(Boolean.class).single();
    }

    private boolean applied(UUID captureId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM capture_resolution WHERE capture_id = :id AND applied_at IS NOT NULL)
                            OR EXISTS (SELECT 1 FROM recipe_revision WHERE capture_id = :id
                                           OR run_id IN (SELECT id FROM processing_run WHERE capture_id = :id))
                            OR EXISTS (SELECT 1 FROM recipe_key WHERE capture_id = :id)""")
                .param("id", captureId).query(Boolean.class).single();
    }

    /** Deletes a capture that never became a recipe, with its queued jobs; false when a job started meanwhile. */
    private boolean deleteUnappliedCapture(UUID captureId) {
        List<String> unused = tx.execute(status -> {
            // locks the jobs: the worker skips locked ones, so none starts until the commit
            List<String> jobs = jdbc.sql("SELECT status FROM job WHERE capture_id = :id FOR UPDATE")
                    .param("id", captureId).query(String.class).list();
            if (jobs.contains("running") || applied(captureId)) {
                return null;
            }
            CaptureDeletionService.allowDeletes(jdbc, true);
            List<String> blobs = captures.deleteRows(captureId);
            CaptureDeletionService.allowDeletes(jdbc, false);
            return janitor.deleteRows(blobs);
        });
        if (unused == null) {
            return false;
        }
        janitor.deleteFiles(unused);
        return true;
    }
}
