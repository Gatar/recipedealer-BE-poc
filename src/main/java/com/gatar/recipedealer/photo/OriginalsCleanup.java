package com.gatar.recipedealer.photo;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.blob.BlobJanitor;
import com.gatar.recipedealer.blob.BlobRef;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.capture.CaptureDeletionService;
import com.gatar.recipedealer.common.Images;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.processing.JobQueue;
import com.gatar.recipedealer.processing.ProcessingRepository;
import com.gatar.recipedealer.recipe.RecipeRepository;

/**
 * Removes the phone's originals (PDFs, photos, screenshots) of decided captures {@code keep-for} (7 days) after the
 * decision (docs/accounts-simplification.md §14, "Przechowywanie"): they are needed only for the first reading, the
 * dish photo, the PDF photo, "try again" before the decision and an admin reprocessing to fix our mistake.
 * <ul>
 * <li>Only captures that are {@code done} (every candidate decided), with no job queued or running, whose last
 * decision and last state change are older than {@code keep-for}; waiting or failed captures keep their originals.</li>
 * <li>The default household is left out (regression corpus and model comparisons are built from it).</li>
 * <li>A photo or screenshot that is a live recipe's thumbnail is kept as a WebP copy first ({@code dish_photo} of the
 * capture's run, so {@code RecipeRepository.CAPTURE_PHOTO} finds it); the photo found in a PDF ({@code pdf_image})
 * and dish cut-outs stay anyway.</li>
 * <li>The attachment rows are deleted (switch {@code rd.delete_capture}, V15) and recorded in
 * {@code attachment_removal}; files go once nothing else uses them ({@link BlobJanitor}).</li>
 * </ul>
 * Mode {@code delete} is the default since 2026-12-09 (the dry-run list was reviewed); {@code dry-run} only logs
 * what would go.
 */
@Service
public class OriginalsCleanup {

    private static final Logger log = LoggerFactory.getLogger(OriginalsCleanup.class);
    static final int BATCH = 200;

    public enum Mode { OFF, DRY_RUN, DELETE }

    public record Removal(UUID captureId, UUID householdId, int files, long bytes, boolean removed) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final BlobStore blobs;
    private final BlobJanitor janitor;
    private final ProcessingRepository processing;
    private final JobQueue jobs;
    private final RecipeRepository recipes;
    private final Mode mode;
    private final Duration keepFor;

    public OriginalsCleanup(JdbcClient jdbc, TransactionTemplate tx, BlobStore blobs, BlobJanitor janitor,
                            ProcessingRepository processing, JobQueue jobs, RecipeRepository recipes,
                            @Value("${recipedealer.originals.mode:delete}") String mode,
                            @Value("${recipedealer.originals.keep-for:7d}") Duration keepFor) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.blobs = blobs;
        this.janitor = janitor;
        this.processing = processing;
        this.jobs = jobs;
        this.recipes = recipes;
        this.mode = Mode.valueOf(mode.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
        this.keepFor = keepFor;
    }

    public Mode mode() {
        return mode;
    }

    /** One pass in the configured mode. */
    public List<Removal> sweep() {
        return sweep(mode);
    }

    /** One pass of at most {@link #BATCH} captures in the given mode (tests). */
    public List<Removal> sweep(Mode mode) {
        if (mode == Mode.OFF) {
            return List.of();
        }
        List<Removal> result = new ArrayList<>();
        for (UUID captureId : due()) {
            try {
                Removal removal = mode == Mode.DELETE ? remove(captureId, false) : preview(captureId);
                if (removal != null) {
                    result.add(removal);
                }
            } catch (RuntimeException | IOException e) {
                log.warn("Could not remove the originals of capture {}", captureId, e);
            }
        }
        if (!result.isEmpty()) {
            long bytes = result.stream().mapToLong(Removal::bytes).sum();
            int files = result.stream().mapToInt(Removal::files).sum();
            log.info("Originals cleanup ({}): {} files, {} bytes of {} captures", mode.name().toLowerCase(Locale.ROOT),
                    files, bytes, result.size());
        }
        return result;
    }

    private static final String DUE = """
            SELECT c.id FROM capture c JOIN capture_state s ON s.capture_id = c.id
            WHERE s.status = 'done' AND c.household_id <> :defaultHousehold
              AND EXISTS (SELECT 1 FROM capture_attachment a WHERE a.capture_id = c.id)
              AND greatest(s.updated_at, (SELECT max(r.applied_at) FROM capture_resolution r WHERE r.capture_id = c.id))
                  < now() - make_interval(secs => :seconds)
              AND NOT EXISTS (SELECT 1 FROM job j WHERE j.capture_id = c.id AND j.status IN ('queued', 'running'))
            """;

    private List<UUID> due() {
        return jdbc.sql(DUE + " ORDER BY s.updated_at LIMIT " + BATCH)
                .param("defaultHousehold", Households.DEFAULT_ID).param("seconds", (double) keepFor.toSeconds())
                .query(UUID.class).list();
    }

    private record Attachment(String name, String role, String mediaType, String sha256, long size, boolean thumbnail) {
    }

    private List<Attachment> attachments(UUID captureId) {
        return jdbc.sql("""
                        SELECT a.name, a.role, a.media_type, a.blob_sha256, a.size_bytes,
                               EXISTS (SELECT 1 FROM recipe r WHERE r.thumbnail_blob = a.blob_sha256
                                         AND r.deleted_at IS NULL AND r.merged_into IS NULL) AS thumbnail
                        FROM capture_attachment a WHERE a.capture_id = :id ORDER BY a.name""")
                .param("id", captureId)
                .query((rs, n) -> new Attachment(rs.getString("name"), rs.getString("role"), rs.getString("media_type"),
                        rs.getString("blob_sha256"), rs.getLong("size_bytes"), rs.getBoolean("thumbnail")))
                .list();
    }

    private UUID household(UUID captureId) {
        return jdbc.sql("SELECT household_id FROM capture WHERE id = :id").param("id", captureId).query(UUID.class).single();
    }

    private Removal preview(UUID captureId) {
        List<Attachment> attachments = attachments(captureId);
        UUID household = household(captureId);
        long bytes = attachments.stream().mapToLong(Attachment::size).sum();
        for (Attachment a : attachments) {
            log.info("Originals cleanup (dry run) would remove {} '{}' ({}, {} bytes{}) of capture {} in household {}",
                    a.role(), a.name(), a.mediaType(), a.size(), a.thumbnail() ? ", kept as a WebP thumbnail" : "",
                    captureId, household);
        }
        return new Removal(captureId, household, attachments.size(), bytes, false);
    }

    /**
     * Removes the capture's originals now, whatever its age or state (a deleted household, stage 8); a thumbnail
     * original stays as a WebP recipe photo. Null when there is nothing to remove or a job of the capture is queued
     * or running.
     */
    public Removal removeNow(UUID captureId) throws IOException {
        return remove(captureId, true);
    }

    private Removal remove(UUID captureId, boolean now) throws IOException {
        // the thumbnail copies are encoded before the transaction; a rollback leaves only an orphan blob
        List<Attachment> before = attachments(captureId);
        List<String[]> copies = new ArrayList<>();
        for (Attachment a : before) {
            if (a.thumbnail() && !"pdf".equals(a.role())) {
                copies.add(new String[] {a.name(), webpCopy(a.sha256())});
            }
        }
        List<String> deletedBlobs = new ArrayList<>();
        Removal removal = tx.execute(status -> {
            processing.lockState(captureId);
            if (jobs.hasActive(captureId) || (now ? attachments(captureId).isEmpty()
                    : !jdbc.sql("(" + DUE + ") INTERSECT SELECT CAST(:id AS uuid)")
                    .param("defaultHousehold", Households.DEFAULT_ID).param("seconds", (double) keepFor.toSeconds())
                    .param("id", captureId).query(UUID.class).optional().isPresent())) {
                return null; // processed or decided again meanwhile
            }
            List<Attachment> attachments = attachments(captureId);
            for (String[] copy : copies) {
                if (!keepThumbnail(captureId, copy[0], copy[1])) {
                    log.warn("Originals cleanup: capture {} has no run to keep its thumbnail with; its originals stay",
                            captureId);
                    status.setRollbackOnly();
                    return null;
                }
            }
            recipes.refreshThumbnails(captureId);
            jdbc.sql("""
                            INSERT INTO attachment_removal (capture_id, attachment_name, role, media_type, size_bytes)
                            SELECT capture_id, name, role, media_type, size_bytes FROM capture_attachment
                            WHERE capture_id = :id""")
                    .param("id", captureId).update();
            CaptureDeletionService.allowDeletes(jdbc, true);
            jdbc.sql("DELETE FROM capture_attachment WHERE capture_id = :id").param("id", captureId).update();
            CaptureDeletionService.allowDeletes(jdbc, false);
            deletedBlobs.addAll(janitor.deleteRows(attachments.stream().map(Attachment::sha256).toList()));
            return new Removal(captureId, household(captureId), attachments.size(),
                    attachments.stream().mapToLong(Attachment::size).sum(), true);
        });
        janitor.deleteFiles(deletedBlobs);
        if (removal != null) {
            log.info("Originals cleanup removed {} files ({} bytes) of capture {}", removal.files(), removal.bytes(),
                    captureId);
        }
        return removal;
    }

    /** The original photo as a WebP of at most 1280 px ({@link Images#photo}); returns its blob. */
    private String webpCopy(String sha256) throws IOException {
        byte[] original;
        try (InputStream in = blobs.open(sha256)) {
            original = in.readAllBytes();
        }
        BufferedImage image = Images.read(original);
        BlobRef copy = blobs.put(new ByteArrayInputStream(Images.photo(image)));
        jdbc.sql("INSERT INTO blob (sha256, size_bytes) VALUES (:sha256, :size) ON CONFLICT (sha256) DO NOTHING")
                .param("sha256", copy.sha256()).param("size", copy.sizeBytes()).update();
        return copy.sha256();
    }

    /**
     * Records the copy as the dish photo of the capture's newest succeeded run that has none (a capture no LLM run
     * judged: its heuristic run), so the thumbnail query uses it instead of the attachment. False if there is none.
     */
    private boolean keepThumbnail(UUID captureId, String attachmentName, String sha256) {
        return jdbc.sql("""
                        INSERT INTO dish_photo (run_id, capture_id, attachment_name, blob_sha256, media_type)
                        SELECT pr.id, pr.capture_id, :name, :sha256, :mediaType FROM processing_run pr
                        WHERE pr.capture_id = :id AND pr.status = 'succeeded' AND pr.purpose <> 'comparison'
                          AND NOT EXISTS (SELECT 1 FROM dish_photo d WHERE d.run_id = pr.id)
                        ORDER BY pr.finished_at DESC, pr.id DESC LIMIT 1""")
                .param("id", captureId).param("name", attachmentName).param("sha256", sha256)
                .param("mediaType", Images.WEBP).update() == 1;
    }
}
