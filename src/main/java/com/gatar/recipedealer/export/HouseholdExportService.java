package com.gatar.recipedealer.export;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.NoSuchFileException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The household data export: one ZIP with {@code export.json} (the whole household: logins, persons, devices, live
 * recipes with all revisions, captures, earlier exports) and {@code photos/} (the uploaded photos the live recipes
 * show). The same file for every person of the household and for the admin. An app export is allowed once per
 * {@link #APP_INTERVAL} per household; one that failed or was cut off does not count.
 */
@Service
public class HouseholdExportService {

    public static final String APP_INTERVAL = "30 days";
    public static final int EXPORT_VERSION = 1;
    /** A started export without an end older than this is taken as dead (the server stopped while writing). */
    private static final String STALE_AFTER = "1 hour";

    private static final Logger log = LoggerFactory.getLogger(HouseholdExportService.class);

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final LoginIdentities identities;
    private final Limits limits;
    private final BlobStore blobs;
    private final TransactionTemplate tx;
    private final TransactionTemplate snapshot;

    public HouseholdExportService(JdbcClient jdbc, JsonMapper json, LoginIdentities identities, Limits limits,
                                  BlobStore blobs, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.json = json;
        this.identities = identities;
        this.limits = limits;
        this.blobs = blobs;
        this.tx = new TransactionTemplate(transactions);
        this.snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExportFile(int exportVersion, Instant exportedAt, HouseholdPart household,
                             List<LoginIdentities.LoginView> logins, List<PersonPart> persons, List<DevicePart> devices,
                             List<RecipePart> recipes, List<CapturePart> captures, List<ExportPart> exports,
                             List<FeedbackPart> feedback) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HouseholdPart(UUID householdId, String name, Instant createdAt, String plan, Instant deletedAt) {
    }

    public record PersonPart(UUID personId, String name, boolean owner, Instant createdAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DevicePart(UUID deviceId, UUID personId, String deviceName, String deviceModel, Instant createdAt,
                             Instant lastUsedAt, Instant revokedAt) {
    }

    /** {@code photos}: paths inside the ZIP of the uploaded photos the head shows. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecipePart(UUID recipeId, Instant createdAt, Instant updatedAt, List<String> tags, List<String> urls,
                             List<String> photos, JsonNode recipe, List<RevisionPart> revisions) {
    }

    /** All revisions, oldest first; non-head revisions after the head are proposals. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RevisionPart(UUID revisionId, UUID parentId, boolean head, String origin, UUID personId,
                               String personName, UUID deviceId, UUID captureId, Instant createdAt, JsonNode recipe) {
    }

    /** What the user shared: the share intent and the source part of the capture. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CapturePart(UUID captureId, Instant receivedAt, UUID personId, UUID deviceId, String sourceType,
                              String sourceUrl, JsonNode share, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExportPart(Instant startedAt, Instant completedAt, String source, UUID deviceId) {
    }

    /** Feedback the household's persons sent from the app (docs/feedback.md), without the admin's status or note. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FeedbackPart(Instant createdAt, UUID personId, UUID deviceId, String source, String text) {
    }

    private record Photo(String sha256, String path) {
    }

    private record Snapshot(ExportFile file, List<Photo> photos) {
    }

    /**
     * Starts an app export of the caller's household: 429 {@code export_limit_reached} (with {@code nextExportAt})
     * when the household has a completed app export within 30 days, 409 {@code export_running} while another export
     * of the household is being written. Returns the export id for {@link #write}.
     */
    public UUID startApp(UUID householdId, UUID deviceId) {
        return tx.execute(status -> {
            jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", householdId).query().listOfRows();
            Instant next = jdbc.sql("""
                            SELECT max(completed_at) + interval '%s' AS next FROM household_export
                            WHERE household_id = :household AND source = 'app'
                              AND completed_at > now() - interval '%s'""".formatted(APP_INTERVAL, APP_INTERVAL))
                    .param("household", householdId)
                    .query((rs, n) -> Jdbc.instant(rs, "next"))
                    .list().getFirst();
            if (next != null) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "export_limit_reached",
                        "the household was exported less than 30 days ago").with("nextExportAt", next);
            }
            boolean running = jdbc.sql("""
                            SELECT EXISTS (SELECT 1 FROM household_export WHERE household_id = :household
                                             AND completed_at IS NULL AND failed_at IS NULL
                                             AND started_at > now() - interval '%s')""".formatted(STALE_AFTER))
                    .param("household", householdId).query(Boolean.class).single();
            if (running) {
                throw ApiException.conflict("export_running", "another export of the household is being written");
            }
            return insert(householdId, "app", deviceId);
        });
    }

    /** Starts an admin export (no limit); 404 for a household that does not exist (any more). */
    public UUID startAdmin(UUID householdId) {
        return tx.execute(status -> {
            if (jdbc.sql("SELECT count(*) FROM household WHERE id = :id").param("id", householdId)
                    .query(Long.class).single() == 0) {
                throw new NotFoundException("household " + householdId + " not found");
            }
            return insert(householdId, "admin", null);
        });
    }

    /**
     * Writes the ZIP of export {@code exportId} to {@code out}, then marks it completed; on any failure (also a
     * dropped connection) marks it failed, so it does not count against the limit.
     */
    public void write(UUID exportId, UUID householdId, OutputStream out) throws IOException {
        try {
            Snapshot data = snapshot.execute(status -> read(householdId));
            ZipOutputStream zip = new ZipOutputStream(out);
            zip.putNextEntry(new ZipEntry("export.json"));
            zip.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(data.file()));
            zip.closeEntry();
            for (Photo photo : data.photos()) {
                try (InputStream in = blobs.open(photo.sha256())) {
                    zip.putNextEntry(new ZipEntry(photo.path()));
                    in.transferTo(zip);
                    zip.closeEntry();
                } catch (NoSuchFileException e) {
                    log.warn("Export {}: photo {} has no file, left out", exportId, photo.sha256());
                }
            }
            zip.finish();
            out.flush();
        } catch (IOException | RuntimeException e) {
            end(exportId, "failed_at");
            throw e;
        }
        end(exportId, "completed_at");
    }

    private UUID insert(UUID householdId, String source, UUID deviceId) {
        UUID id = Ids.newId();
        jdbc.sql("""
                        INSERT INTO household_export (id, household_id, source, device_id)
                        VALUES (:id, :household, :source, :device)""")
                .param("id", id).param("household", householdId).param("source", source).param("device", deviceId)
                .update();
        return id;
    }

    private void end(UUID exportId, String column) {
        jdbc.sql("UPDATE household_export SET %s = now() WHERE id = :id".formatted(column)).param("id", exportId).update();
    }

    private Snapshot read(UUID householdId) {
        HouseholdPart household = jdbc.sql("SELECT id, name, created_at, deleted_at FROM household WHERE id = :id")
                .param("id", householdId)
                .query((rs, n) -> new HouseholdPart(Jdbc.uuid(rs, "id"), rs.getString("name"),
                        Jdbc.instant(rs, "created_at"), limits.plan(householdId).plan(), Jdbc.instant(rs, "deleted_at")))
                .optional()
                .orElseThrow(() -> new NotFoundException("household " + householdId + " not found"));

        List<PersonPart> persons = jdbc.sql("""
                        SELECT p.id, p.name, p.id = h.owner_person_id AS owner, p.created_at
                        FROM person p JOIN household h ON h.id = p.household_id
                        WHERE p.household_id = :household AND p.deleted_at IS NULL
                        ORDER BY p.created_at, p.id""")
                .param("household", householdId)
                .query((rs, n) -> new PersonPart(Jdbc.uuid(rs, "id"), rs.getString("name"), rs.getBoolean("owner"),
                        Jdbc.instant(rs, "created_at")))
                .list();

        List<DevicePart> devices = jdbc.sql("""
                        SELECT d.id, d.user_id, d.device_name, d.device_model, d.created_at, d.last_used_at, d.revoked_at
                        FROM device_token d JOIN person p ON p.id = d.user_id
                        WHERE p.household_id = :household AND p.deleted_at IS NULL
                        ORDER BY d.created_at, d.id""")
                .param("household", householdId)
                .query((rs, n) -> new DevicePart(Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "user_id"),
                        rs.getString("device_name"), rs.getString("device_model"), Jdbc.instant(rs, "created_at"),
                        Jdbc.instant(rs, "last_used_at"), Jdbc.instant(rs, "revoked_at")))
                .list();

        // uploaded photos the live heads show, as stored (WebP, older uploads JPEG)
        Map<String, Photo> photos = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT DISTINCT u.blob_sha256, u.media_type
                        FROM recipe r JOIN recipe_revision h ON h.id = r.head_revision_id
                             CROSS JOIN LATERAL jsonb_array_elements_text(
                                 CASE WHEN jsonb_typeof(h.content -> 'images') = 'array' THEN h.content -> 'images'
                                      ELSE '[]'::jsonb END) AS img
                             JOIN user_photo u ON u.household_id = r.household_id AND u.blob_sha256 = substr(img, 6)
                        WHERE r.household_id = :household AND r.deleted_at IS NULL AND r.merged_into IS NULL
                          AND img LIKE 'blob:%'
                        ORDER BY u.blob_sha256""")
                .param("household", householdId)
                .query((rs, n) -> {
                    String sha = rs.getString("blob_sha256");
                    String extension = "image/webp".equals(rs.getString("media_type")) ? "webp" : "jpg";
                    return new Photo(sha, "photos/" + sha + "." + extension);
                })
                .list()
                .forEach(photo -> photos.put(photo.sha256(), photo));

        Map<UUID, List<RevisionPart>> revisions = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT v.recipe_id, v.id, v.parent_id, v.id = r.head_revision_id AS head, v.origin, v.user_id,
                               p.name AS person_name, v.device_id, v.capture_id, v.created_at, v.content
                        FROM recipe_revision v JOIN recipe r ON r.id = v.recipe_id LEFT JOIN person p ON p.id = v.user_id
                        WHERE r.household_id = :household AND r.deleted_at IS NULL AND r.merged_into IS NULL
                        ORDER BY v.recipe_id, v.created_at, v.id""")
                .param("household", householdId)
                .query(rs -> {
                    revisions.computeIfAbsent(Jdbc.uuid(rs, "recipe_id"), id -> new ArrayList<>()).add(new RevisionPart(
                            Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "parent_id"), rs.getBoolean("head"),
                            rs.getString("origin"), Jdbc.uuid(rs, "user_id"), rs.getString("person_name"),
                            Jdbc.uuid(rs, "device_id"), Jdbc.uuid(rs, "capture_id"), Jdbc.instant(rs, "created_at"),
                            tree(rs, "content")));
                });

        List<RecipePart> recipes = jdbc.sql("""
                        SELECT r.id, r.created_at, r.updated_at, h.content,
                               ARRAY(SELECT rt.category || ':' || rt.tag FROM recipe_tag rt
                                     WHERE rt.recipe_id = r.id ORDER BY rt.category, rt.tag) AS tags,
                               ARRAY(SELECT k.value FROM recipe_key k WHERE k.recipe_id = r.id AND k.kind = 'CANONICAL_URL'
                                     ORDER BY k.created_at) AS urls
                        FROM recipe r JOIN recipe_revision h ON h.id = r.head_revision_id
                        WHERE r.household_id = :household AND r.deleted_at IS NULL AND r.merged_into IS NULL
                        ORDER BY r.created_at, r.id""")
                .param("household", householdId)
                .query((rs, n) -> {
                    UUID id = Jdbc.uuid(rs, "id");
                    JsonNode content = tree(rs, "content");
                    List<String> shown = new ArrayList<>();
                    content.path("images").forEach(image -> {
                        Photo photo = image.isString() && image.asString().startsWith("blob:")
                                ? photos.get(image.asString().substring(5)) : null;
                        if (photo != null) {
                            shown.add(photo.path());
                        }
                    });
                    return new RecipePart(id, Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "updated_at"),
                            strings(rs, "tags"), strings(rs, "urls"), shown.isEmpty() ? null : shown, content,
                            revisions.getOrDefault(id, List.of()));
                })
                .list();

        List<CapturePart> captures = jdbc.sql("""
                        SELECT c.id, c.received_at, c.user_id, c.device_id, c.source_type, c.source_url,
                               c.body -> 'share' AS share, s.status
                        FROM capture c LEFT JOIN capture_state s ON s.capture_id = c.id
                        WHERE c.household_id = :household
                        ORDER BY c.received_at, c.id""")
                .param("household", householdId)
                .query((rs, n) -> new CapturePart(Jdbc.uuid(rs, "id"), Jdbc.instant(rs, "received_at"),
                        Jdbc.uuid(rs, "user_id"), Jdbc.uuid(rs, "device_id"), rs.getString("source_type"),
                        rs.getString("source_url"), rs.getString("share") == null ? null : tree(rs, "share"),
                        rs.getString("status")))
                .list();

        List<ExportPart> exports = jdbc.sql("""
                        SELECT started_at, completed_at, source, device_id FROM household_export
                        WHERE household_id = :household AND completed_at IS NOT NULL
                        ORDER BY started_at""")
                .param("household", householdId)
                .query((rs, n) -> new ExportPart(Jdbc.instant(rs, "started_at"), Jdbc.instant(rs, "completed_at"),
                        rs.getString("source"), Jdbc.uuid(rs, "device_id")))
                .list();

        List<FeedbackPart> feedback = jdbc.sql("""
                        SELECT created_at, person_id, device_id, source, text FROM feedback
                        WHERE household_id = :household
                        ORDER BY created_at, id""")
                .param("household", householdId)
                .query((rs, n) -> new FeedbackPart(Jdbc.instant(rs, "created_at"), Jdbc.uuid(rs, "person_id"),
                        Jdbc.uuid(rs, "device_id"), rs.getString("source"), rs.getString("text")))
                .list();

        Instant now = jdbc.sql("SELECT now() AS now").query((rs, n) -> Jdbc.instant(rs, "now")).single();
        return new Snapshot(new ExportFile(EXPORT_VERSION, now, household, identities.views(householdId), persons,
                devices, recipes, captures, exports, feedback), List.copyOf(photos.values()));
    }

    private JsonNode tree(ResultSet rs, String column) throws SQLException {
        return json.readTree(rs.getString(column));
    }

    private static List<String> strings(ResultSet rs, String column) throws SQLException {
        return List.of((String[]) rs.getArray(column).getArray());
    }
}
