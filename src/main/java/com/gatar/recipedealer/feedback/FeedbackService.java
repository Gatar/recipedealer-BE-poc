package com.gatar.recipedealer.feedback;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.auth.ServerSettings;
import com.gatar.recipedealer.auth.SlidingWindows;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * Feedback from the app (docs/feedback.md in the meta-repo): text only, typed or spoken and turned into text on the
 * phone through {@code POST /v1/transcriptions}. Tied to the household, person and device of the token. Accepted only
 * while the admin switch {@code feedback_enabled} is on. At most {@value #MAX_PER_DEVICE} per device within 24 h (in
 * memory, reset on restart). Kept {@value #RETENTION_DAYS} days; deleting the person or the household deletes it.
 */
@Service
public class FeedbackService {

    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);

    public static final int MAX_TEXT_CHARS = 4000;
    static final int RETENTION_DAYS = 180;
    static final int MAX_PER_DEVICE = 20;
    private static final Set<String> SOURCES = Set.of("text", "voice");
    private static final Set<String> ORIGINS = Set.of("settings", "menu");
    private static final Set<String> STATUSES = Set.of("new", "read", "done");
    private static final int MAX_NOTE_CHARS = 4000;

    private final JdbcClient jdbc;
    private final ServerSettings settings;
    private final SlidingWindows perDevice = new SlidingWindows(Duration.ofHours(24), 10_000, Clock.systemUTC());

    public FeedbackService(JdbcClient jdbc, ServerSettings settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    /** What the app sends; everything but {@code text} is optional. */
    public record Submission(String text, String source, BigDecimal audioSeconds, String appVersion, Integer versionCode,
                             String buildType, String language, String origin) {
    }

    public UUID submit(Submission request, DevicePrincipal device) {
        if (!settings.feedbackEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "feedback_disabled", "feedback is switched off");
        }
        String text = request.text() == null ? "" : request.text().strip();
        if (text.isEmpty()) {
            throw ApiException.badRequest("text is required");
        }
        if (text.length() > MAX_TEXT_CHARS) {
            throw ApiException.badRequest("text is limited to " + MAX_TEXT_CHARS + " characters");
        }
        String source = request.source() == null ? "text" : request.source();
        if (!SOURCES.contains(source)) {
            throw ApiException.badRequest("source must be 'text' or 'voice'");
        }
        if (request.origin() != null && !ORIGINS.contains(request.origin())) {
            throw ApiException.badRequest("origin must be 'settings' or 'menu'");
        }
        BigDecimal seconds = request.audioSeconds();
        if (seconds != null && (seconds.signum() < 0 || seconds.compareTo(BigDecimal.valueOf(100_000)) >= 0)) {
            throw ApiException.badRequest("audioSeconds is out of range");
        }
        if (!perDevice.tryAdd(device.deviceId().toString(), MAX_PER_DEVICE)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "feedback_limit_reached",
                    "too much feedback from this device today, try tomorrow");
        }
        UUID id = Ids.newId();
        jdbc.sql("""
                        INSERT INTO feedback (id, household_id, person_id, device_id, source, text, audio_seconds,
                                              app_version, version_code, build_type, language, origin)
                        VALUES (:id, :household, :person, :device, :source, :text, :seconds, :appVersion, :versionCode,
                                :buildType, :language, :origin)""")
                .param("id", id).param("household", device.householdId()).param("person", device.personId())
                .param("device", device.deviceId()).param("source", source).param("text", text)
                .param("seconds", "voice".equals(source) ? seconds : null)
                .param("appVersion", cut(request.appVersion(), 40)).param("versionCode", request.versionCode())
                .param("buildType", cut(request.buildType(), 20)).param("language", cut(request.language(), 20))
                .param("origin", request.origin())
                .update();
        return id;
    }

    /** For tests. */
    public void resetLimits() {
        perDevice.reset();
    }

    private static String cut(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.strip();
        return v.length() > max ? v.substring(0, max) : v;
    }

    @Scheduled(fixedDelayString = "${recipedealer.feedback.cleanup-interval:1h}", initialDelayString = "4m")
    public void scheduledCleanup() {
        int deleted = deleteExpired();
        if (deleted > 0) {
            log.info("Deleted {} feedback item(s) older than {} days", deleted, RETENTION_DAYS);
        }
    }

    /** Deletes feedback past the retention; returns how many went. */
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM feedback WHERE created_at < now() - make_interval(days => :days)")
                .param("days", RETENTION_DAYS).update();
    }

    // --- admin ---

    public record Item(UUID id, Instant createdAt, UUID householdId, String householdName, UUID personId,
                       String personName, UUID deviceId, String deviceName, String source, String text,
                       BigDecimal audioSeconds, String appVersion, Integer versionCode, String buildType,
                       String language, String origin, String status, String adminNote) {
    }

    private static final String SELECT = """
            SELECT f.id, f.created_at, f.household_id, h.name AS household_name, f.person_id, p.name AS person_name,
                   f.device_id, d.device_name, f.source, f.text, f.audio_seconds, f.app_version, f.version_code,
                   f.build_type, f.language, f.origin, f.status, f.admin_note
            FROM feedback f JOIN household h ON h.id = f.household_id JOIN person p ON p.id = f.person_id
                 LEFT JOIN device_token d ON d.id = f.device_id
            """;

    /** Newest first; {@code status} / {@code householdId} null = all. */
    public List<Item> list(String status, UUID householdId, int limit) {
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("status must be 'new', 'read' or 'done'");
        }
        return jdbc.sql(SELECT + """
                        WHERE (CAST(:status AS text) IS NULL OR f.status = :status)
                          AND (CAST(:household AS uuid) IS NULL OR f.household_id = :household)
                        ORDER BY f.created_at DESC, f.id
                        LIMIT :limit""")
                .param("status", status).param("household", householdId).param("limit", limit)
                .query((rs, n) -> item(rs))
                .list();
    }

    public Optional<Item> get(UUID id) {
        return jdbc.sql(SELECT + "WHERE f.id = :id").param("id", id).query((rs, n) -> item(rs)).optional();
    }

    public record Counts(long newCount, long total) {
    }

    public Counts counts() {
        return jdbc.sql("SELECT count(*) FILTER (WHERE status = 'new') AS fresh, count(*) AS total FROM feedback")
                .query((rs, n) -> new Counts(rs.getLong("fresh"), rs.getLong("total"))).single();
    }

    /** Changes the status and / or the note (empty note clears it); false for an unknown id. */
    public boolean update(UUID id, String status, String adminNote) {
        if (status == null && adminNote == null) {
            throw ApiException.badRequest("status or adminNote is required");
        }
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("status must be 'new', 'read' or 'done'");
        }
        if (adminNote != null && adminNote.length() > MAX_NOTE_CHARS) {
            throw ApiException.badRequest("adminNote is limited to " + MAX_NOTE_CHARS + " characters");
        }
        String note = adminNote == null ? null : adminNote.strip();
        return jdbc.sql("""
                        UPDATE feedback SET status = coalesce(:status, status),
                                            admin_note = CASE WHEN :setNote THEN nullif(:note, '') ELSE admin_note END
                        WHERE id = :id""")
                .param("status", status).param("setNote", adminNote != null).param("note", note).param("id", id)
                .update() > 0;
    }

    public boolean delete(UUID id) {
        return jdbc.sql("DELETE FROM feedback WHERE id = :id").param("id", id).update() > 0;
    }

    /** Requests for deletion: all feedback of a household; returns how many went. */
    public int deleteForHousehold(UUID householdId) {
        return jdbc.sql("DELETE FROM feedback WHERE household_id = :id").param("id", householdId).update();
    }

    private static Item item(java.sql.ResultSet rs) throws java.sql.SQLException {
        Integer versionCode = (Integer) rs.getObject("version_code");
        return new Item(Jdbc.uuid(rs, "id"), Jdbc.instant(rs, "created_at"), Jdbc.uuid(rs, "household_id"),
                rs.getString("household_name"), Jdbc.uuid(rs, "person_id"), rs.getString("person_name"),
                Jdbc.uuid(rs, "device_id"), rs.getString("device_name"), rs.getString("source"), rs.getString("text"),
                rs.getBigDecimal("audio_seconds"), rs.getString("app_version"), versionCode, rs.getString("build_type"),
                rs.getString("language"), rs.getString("origin"), rs.getString("status"), rs.getString("admin_note"));
    }
}
