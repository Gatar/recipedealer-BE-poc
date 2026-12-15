package com.gatar.recipedealer.diagnostics;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.auth.LoginRateLimiter;
import com.gatar.recipedealer.auth.ServerSettings;
import com.gatar.recipedealer.auth.SlidingWindows;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Crash reports from the app, sent only with the user's consent (docs/crash-reporting.md in the meta-repo, §2–§4).
 * A valid device token ties the report to the device and its household; without one (preview mode, before a login,
 * or a dead token) the report is anonymous. Limits in memory (reset on restart): 50 per device within 24 h, 20 per
 * client address within an hour and 500 anonymous reports within 24 h in total (beyond that they are dropped
 * silently, so apps do not retry). Kept {@value #RETENTION_DAYS} days.
 */
@Service
public class CrashReportService {

    private static final Logger log = LoggerFactory.getLogger(CrashReportService.class);

    /** The whole request body; checked before parsing. */
    public static final int MAX_BODY_BYTES = 1536 * 1024;
    /** Base64 of the (gzipped from app 2.8.2) Tombstone protobuf; a phone's raw tombstone is often over 400 KB. */
    public static final int MAX_TOMBSTONE_CHARS = 1024 * 1024;
    static final int RETENTION_DAYS = 90;
    static final int MAX_PER_DEVICE = 50;
    static final int MAX_PER_ADDRESS = 20;
    static final int MAX_ANONYMOUS = 500;
    private static final String ANONYMOUS_KEY = "anonymous";
    private static final Set<String> KINDS = Set.of("crash", "anr", "native_crash", "low_memory");

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final ServerSettings settings;
    private final SlidingWindows perDevice = new SlidingWindows(Duration.ofHours(24), 10_000, Clock.systemUTC());
    private final SlidingWindows perAddress = new SlidingWindows(Duration.ofHours(1), 10_000, Clock.systemUTC());
    private final SlidingWindows anonymous = new SlidingWindows(Duration.ofHours(24), 10, Clock.systemUTC());

    public CrashReportService(JdbcClient jdbc, JsonMapper json, ServerSettings settings) {
        this.jdbc = jdbc;
        this.json = json;
        this.settings = settings;
    }

    /** Whether reports are accepted at all (admin switch {@code crash_reports_disabled}). */
    public boolean enabled() {
        return !settings.crashReportsDisabled();
    }

    /** Validates and stores one report; returns false when it was dropped (anonymous cap). */
    public boolean accept(byte[] body, DevicePrincipal device) {
        Report report = parse(body);
        if (device != null) {
            if (!perDevice.tryAdd(device.deviceId().toString(), MAX_PER_DEVICE)) {
                throw tooMany();
            }
        } else {
            String address = LoginRateLimiter.clientAddress();
            if (address != null && !perAddress.tryAdd(address, MAX_PER_ADDRESS)) {
                throw tooMany();
            }
            if (!anonymous.tryAdd(ANONYMOUS_KEY, MAX_ANONYMOUS)) {
                return false;
            }
        }
        insert(report, device);
        return true;
    }

    /** For tests. */
    public void resetLimits() {
        perDevice.reset();
        perAddress.reset();
        anonymous.reset();
    }

    private static ApiException tooMany() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", "too many crash reports, try later");
    }

    record Report(String kind, Instant occurredAt, String appVersion, int versionCode, String buildType,
                  int androidSdk, String deviceManufacturer, String deviceModel, String appLanguage,
                  Boolean foreground, String thread, String exceptionClass, String stackTrace, String anrTrace,
                  String nativeTombstone, String exitDescription, ObjectNode context) {
    }

    Report parse(byte[] body) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException e) {
            throw ApiException.badRequest("crash report is not valid JSON: " + e.getOriginalMessage());
        }
        if (root == null || !root.isObject()) {
            throw ApiException.badRequest("crash report must be a JSON object");
        }
        String kind = required(root, "kind", 50);
        Instant occurredAt;
        try {
            occurredAt = Instant.parse(required(root, "occurredAt", 50));
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("occurredAt must be an ISO 8601 instant");
        }
        return new Report(KINDS.contains(kind) ? kind : "other", occurredAt,
                required(root, "appVersion", 50), requiredInt(root, "versionCode"), required(root, "buildType", 20),
                requiredInt(root, "androidSdk"), required(root, "deviceManufacturer", 100),
                required(root, "deviceModel", 100), optional(root, "appLanguage", 35), optionalBoolean(root, "foreground"),
                optional(root, "thread", 200), optional(root, "exceptionClass", 300),
                optional(root, "stackTrace", 64 * 1024), optional(root, "anrTrace", 256 * 1024),
                optional(root, "nativeTombstone", MAX_TOMBSTONE_CHARS), optional(root, "exitDescription", 1024),
                context(root.get("context")));
    }

    /** The known context fields only, each checked; unknown keys are dropped. */
    private ObjectNode context(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw ApiException.badRequest("context must be an object");
        }
        ObjectNode context = json.createObjectNode();
        putString(context, node, "screen", 200);
        putString(context, node, "recipeId", 100);
        JsonNode captures = node.get("captures");
        if (captures != null && !captures.isNull()) {
            if (!captures.isArray() || captures.size() > 3) {
                throw ApiException.badRequest("context.captures must be an array of at most 3 objects");
            }
            ArrayNode list = context.putArray("captures");
            for (JsonNode capture : captures) {
                if (!capture.isObject()) {
                    throw ApiException.badRequest("context.captures must be an array of at most 3 objects");
                }
                ObjectNode item = list.addObject();
                putString(item, capture, "captureId", 100);
                putString(item, capture, "sourceType", 20);
                putString(item, capture, "sourceUrl", 2048);
                putString(item, capture, "sourceMimeType", 200);
                putString(item, capture, "stage", 50);
                JsonNode size = capture.get("sourceSize");
                if (size != null && !size.isNull()) {
                    if (!size.isIntegralNumber()) {
                        throw ApiException.badRequest("context.captures[].sourceSize must be an integer");
                    }
                    item.put("sourceSize", size.asLong());
                }
            }
        }
        return context.isEmpty() ? null : context;
    }

    private static void putString(ObjectNode target, JsonNode source, String field, int maxBytes) {
        String value = optional(source, field, maxBytes);
        if (value != null) {
            target.put(field, value);
        }
    }

    private static String required(JsonNode root, String field, int maxBytes) {
        String value = optional(root, field, maxBytes);
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(field + " is required");
        }
        return value;
    }

    private static int requiredInt(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw ApiException.badRequest(field + " must be an integer");
        }
        return node.asInt();
    }

    private static String optional(JsonNode root, String field, int maxBytes) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw ApiException.badRequest(field + " must be a string");
        }
        String value = node.asString();
        if (value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw ApiException.badRequest(field + " is longer than " + maxBytes + " bytes");
        }
        return value;
    }

    private static Boolean optionalBoolean(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isBoolean()) {
            throw ApiException.badRequest(field + " must be a boolean");
        }
        return node.asBoolean();
    }

    private void insert(Report r, DevicePrincipal device) {
        CrashFingerprint.Result fp = CrashFingerprint.of(r.kind(), r.exceptionClass(), r.stackTrace(), r.anrTrace(),
                r.exitDescription());
        jdbc.sql("""
                        INSERT INTO crash_report (id, device_id, household_id, kind, occurred_at, app_version, version_code,
                                                  build_type, android_sdk, device_manufacturer, device_model, app_language,
                                                  foreground, thread, exception_class, top_frame, stack_trace, anr_trace,
                                                  native_tombstone, exit_description, context, fingerprint)
                        VALUES (:id, :device, :household, :kind, :occurredAt, :appVersion, :versionCode, :buildType,
                                :androidSdk, :manufacturer, :model, :language, :foreground, :thread, :exception, :topFrame,
                                :stackTrace, :anrTrace, :tombstone, :exitDescription, CAST(:context AS jsonb), :fingerprint)""")
                .param("id", Ids.newId())
                .param("device", device == null ? null : device.deviceId())
                .param("household", device == null ? null : device.householdId())
                .param("kind", r.kind())
                .param("occurredAt", Jdbc.timestamp(r.occurredAt()))
                .param("appVersion", r.appVersion())
                .param("versionCode", r.versionCode())
                .param("buildType", r.buildType())
                .param("androidSdk", r.androidSdk())
                .param("manufacturer", r.deviceManufacturer())
                .param("model", r.deviceModel())
                .param("language", r.appLanguage())
                .param("foreground", r.foreground())
                .param("thread", r.thread())
                .param("exception", fp.exceptionClass())
                .param("topFrame", fp.topFrame())
                .param("stackTrace", r.stackTrace())
                .param("anrTrace", r.anrTrace())
                .param("tombstone", r.nativeTombstone())
                .param("exitDescription", r.exitDescription())
                .param("context", r.context() == null ? null : json.writeValueAsString(r.context()))
                .param("fingerprint", fp.fingerprint())
                .update();
    }

    @Scheduled(fixedDelayString = "${recipedealer.crash-reports.cleanup-interval:1h}", initialDelayString = "3m")
    public void scheduledCleanup() {
        int deleted = deleteExpired();
        if (deleted > 0) {
            log.info("Deleted {} crash report(s) older than {} days", deleted, RETENTION_DAYS);
        }
    }

    /** Deletes reports past the retention; returns how many went. */
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM crash_report WHERE received_at < now() - make_interval(days => :days)")
                .param("days", RETENTION_DAYS).update();
    }

    // --- admin ---

    public record Group(String buildType, int versionCode, String appVersion, String fingerprint, String kind,
                        String exceptionClass, String topFrame, long reports, long devices, Instant firstReceivedAt,
                        Instant lastReceivedAt) {
    }

    /** Groups received since {@code since}; {@code buildType} null = every build type. */
    public List<Group> groups(Instant since, String buildType, int limit) {
        return jdbc.sql("""
                        SELECT build_type, version_code, max(app_version) AS app_version, fingerprint, min(kind) AS kind,
                               max(exception_class) AS exception_class, max(top_frame) AS top_frame,
                               count(*) AS reports, count(DISTINCT device_id) AS devices,
                               min(received_at) AS first_received, max(received_at) AS last_received
                        FROM crash_report
                        WHERE received_at >= :since AND (CAST(:buildType AS text) IS NULL OR build_type = :buildType)
                        GROUP BY build_type, version_code, fingerprint
                        ORDER BY last_received DESC
                        LIMIT :limit""")
                .param("since", Jdbc.timestamp(since)).param("buildType", buildType).param("limit", limit)
                .query((rs, n) -> new Group(rs.getString("build_type"), rs.getInt("version_code"),
                        rs.getString("app_version"), rs.getString("fingerprint"), rs.getString("kind"),
                        rs.getString("exception_class"), rs.getString("top_frame"), rs.getLong("reports"),
                        rs.getLong("devices"), Jdbc.instant(rs, "first_received"), Jdbc.instant(rs, "last_received")))
                .list();
    }

    public record Summary(UUID id, Instant receivedAt, Instant occurredAt, String kind, String appVersion,
                          int versionCode, String buildType, int androidSdk, String deviceManufacturer,
                          String deviceModel, UUID deviceId, UUID householdId, String exceptionClass, String topFrame,
                          String fingerprint) {
    }

    public record Filter(String fingerprint, Integer versionCode, UUID householdId, UUID deviceId) {
    }

    public List<Summary> list(Filter filter, int limit) {
        return jdbc.sql("""
                        SELECT id, received_at, occurred_at, kind, app_version, version_code, build_type, android_sdk,
                               device_manufacturer, device_model, device_id, household_id, exception_class, top_frame,
                               fingerprint
                        FROM crash_report
                        WHERE (CAST(:fingerprint AS text) IS NULL OR fingerprint = :fingerprint)
                          AND (CAST(:versionCode AS integer) IS NULL OR version_code = :versionCode)
                          AND (CAST(:household AS uuid) IS NULL OR household_id = :household)
                          AND (CAST(:device AS uuid) IS NULL OR device_id = :device)
                        ORDER BY received_at DESC
                        LIMIT :limit""")
                .param("fingerprint", filter.fingerprint()).param("versionCode", filter.versionCode())
                .param("household", filter.householdId()).param("device", filter.deviceId()).param("limit", limit)
                .query((rs, n) -> new Summary(Jdbc.uuid(rs, "id"), Jdbc.instant(rs, "received_at"),
                        Jdbc.instant(rs, "occurred_at"), rs.getString("kind"), rs.getString("app_version"),
                        rs.getInt("version_code"), rs.getString("build_type"), rs.getInt("android_sdk"),
                        rs.getString("device_manufacturer"), rs.getString("device_model"), Jdbc.uuid(rs, "device_id"),
                        Jdbc.uuid(rs, "household_id"), rs.getString("exception_class"), rs.getString("top_frame"),
                        rs.getString("fingerprint")))
                .list();
    }

    public record Detail(Summary summary, String appLanguage, Boolean foreground, String thread, String stackTrace,
                         String anrTrace, String nativeTombstone, String exitDescription, JsonNode context) {
    }

    public java.util.Optional<Detail> detail(UUID id) {
        return jdbc.sql("""
                        SELECT id, received_at, occurred_at, kind, app_version, version_code, build_type, android_sdk,
                               device_manufacturer, device_model, device_id, household_id, exception_class, top_frame,
                               fingerprint, app_language, foreground, thread, stack_trace, anr_trace, native_tombstone,
                               exit_description, context::text AS context
                        FROM crash_report WHERE id = :id""")
                .param("id", id)
                .query((rs, n) -> new Detail(new Summary(Jdbc.uuid(rs, "id"), Jdbc.instant(rs, "received_at"),
                        Jdbc.instant(rs, "occurred_at"), rs.getString("kind"), rs.getString("app_version"),
                        rs.getInt("version_code"), rs.getString("build_type"), rs.getInt("android_sdk"),
                        rs.getString("device_manufacturer"), rs.getString("device_model"), Jdbc.uuid(rs, "device_id"),
                        Jdbc.uuid(rs, "household_id"), rs.getString("exception_class"), rs.getString("top_frame"),
                        rs.getString("fingerprint")),
                        rs.getString("app_language"), (Boolean) rs.getObject("foreground"), rs.getString("thread"),
                        rs.getString("stack_trace"), rs.getString("anr_trace"), rs.getString("native_tombstone"),
                        rs.getString("exit_description"),
                        rs.getString("context") == null ? null : json.readTree(rs.getString("context"))))
                .optional();
    }

    /** Deletes the reports of a household or a device (requests for deletion); returns how many went. */
    public int delete(UUID householdId, UUID deviceId) {
        return jdbc.sql("""
                        DELETE FROM crash_report
                        WHERE (CAST(:household AS uuid) IS NOT NULL AND household_id = :household)
                           OR (CAST(:device AS uuid) IS NOT NULL AND device_id = :device)""")
                .param("household", householdId).param("device", deviceId).update();
    }
}
