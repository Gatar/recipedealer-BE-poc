package com.gatar.recipedealer.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.auth.ServerSettings;

/** Crash reports: with and without a token, limits, the admin switch, deletion with the device, retention, admin. */
@IntegrationTest
class CrashReportTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CrashReportService service;

    @Autowired
    ServerSettings settings;

    @BeforeEach
    void resetLimits() {
        service.resetLimits();
    }

    @AfterEach
    void switchBack() {
        settings.setCrashReportsDisabled(false, "test");
    }

    private static String report(String model) {
        return report(model, "crash");
    }

    private static String report(String model, String kind) {
        return """
                {"kind": "%s", "occurredAt": "2026-12-15T10:15:30Z", "appVersion": "2.8.0", "versionCode": 58,
                 "buildType": "release", "androidSdk": 35, "deviceManufacturer": "Google", "deviceModel": "%s",
                 "appLanguage": "pl", "foreground": true, "thread": "main",
                 "exceptionClass": "java.lang.IllegalStateException",
                 "stackTrace": "java.lang.RuntimeException: wrap\\n\\tat a.b.c(SourceFile:1)\\nCaused by: java.lang.IllegalStateException: boom\\n\\tat a.d.e(SourceFile:12)\\n\\tat a.d.f(SourceFile:30)",
                 "context": {"screen": "recipe/{id}/edit?revision={revision}", "recipeId": "r1", "extra": "dropped",
                             "captures": [{"captureId": "c1", "sourceType": "WEB", "sourceUrl": "https://example.com/x",
                                           "stage": "web", "sourceSize": 123}]}}"""
                .formatted(kind, model);
    }

    private MvcTestResult post(String body, String token, String address) {
        var request = mvc.post().uri("/v1/diagnostics/crash-reports").contentType(MediaType.APPLICATION_JSON)
                .content(body).with(r -> {
                    r.setRemoteAddr(address);
                    return r;
                });
        if (token != null) {
            request = request.header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token));
        }
        return request.exchange();
    }

    private int count(String model) {
        return jdbc.sql("SELECT count(*) FROM crash_report WHERE device_model = :m").param("m", model)
                .query(Integer.class).single();
    }

    private record Device(String token, UUID personId, UUID deviceId) {
    }

    private Device enroll(String name) {
        String body = TestAuth.body(TestAuth.enrollRequest(mvc, name, name));
        return new Device(TestAuth.read(body, "$.token"), UUID.fromString(TestAuth.read(body, "$.personId")),
                UUID.fromString(TestAuth.read(body, "$.deviceId")));
    }

    private MvcTestResult admin(HttpMethod method, String uri) {
        return mvc.method(method).uri(uri).header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
    }

    @Test
    void anAnonymousReportIsStoredWithItsCheckedContext() {
        String model = "anon-" + UUID.randomUUID();
        assertThat(post(report(model), null, "198.51.100.1")).hasStatus(202);

        var row = jdbc.sql("""
                        SELECT device_id, household_id, kind, exception_class, top_frame, context::text AS context
                        FROM crash_report WHERE device_model = :m""").param("m", model).query().singleRow();
        assertThat(row.get("device_id")).isNull();
        assertThat(row.get("household_id")).isNull();
        assertThat(row.get("kind")).isEqualTo("crash");
        assertThat(row.get("exception_class")).isEqualTo("java.lang.IllegalStateException");
        assertThat(row.get("top_frame")).isEqualTo("a.d.e");
        assertThat((String) row.get("context")).contains("https://example.com/x").contains("\"sourceSize\": 123")
                .doesNotContain("dropped");
    }

    @Test
    void aValidTokenTiesTheReportToItsDeviceAndADeadTokenMakesItAnonymous() {
        Device device = enroll("Crash-" + UUID.randomUUID().toString().substring(0, 8));
        String model = "token-" + UUID.randomUUID();
        assertThat(post(report(model), device.token(), "198.51.100.2")).hasStatus(202);
        assertThat(jdbc.sql("SELECT device_id FROM crash_report WHERE device_model = :m").param("m", model)
                .query(UUID.class).single()).isEqualTo(device.deviceId());

        String dead = "dead-" + UUID.randomUUID();
        assertThat(post(report(dead), "rd_not-a-token", "198.51.100.2")).hasStatus(202);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/devices/" + device.deviceId())).hasStatus(204);
        assertThat(post(report(dead), device.token(), "198.51.100.2")).hasStatus(202);
        assertThat(jdbc.sql("SELECT count(*) FROM crash_report WHERE device_model = :m AND device_id IS NULL")
                .param("m", dead).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void invalidReportsAreRejectedAndUnknownKindsKept() {
        assertThat(post("{\"kind\": \"crash\"}", null, "198.51.100.3")).hasStatus(400)
                .bodyJson().extractingPath("$.error").isEqualTo("invalid_request");
        assertThat(post("not json", null, "198.51.100.3")).hasStatus(400);
        assertThat(post(report("x").replace("\"versionCode\": 58", "\"versionCode\": \"58\""), null, "198.51.100.3"))
                .hasStatus(400);

        String model = "kind-" + UUID.randomUUID();
        assertThat(post(report(model, "future_kind"), null, "198.51.100.3")).hasStatus(202);
        assertThat(jdbc.sql("SELECT kind FROM crash_report WHERE device_model = :m").param("m", model)
                .query(String.class).single()).isEqualTo("other");
    }

    @Test
    void aTooLargeBodyIsRefused() {
        String big = report("big").replace("\"thread\": \"main\"",
                "\"thread\": \"" + "x".repeat(CrashReportService.MAX_BODY_BYTES) + "\"");
        assertThat(post(big, null, "198.51.100.4")).hasStatus(413)
                .bodyJson().extractingPath("$.error").isEqualTo("crash_report_too_large");
    }

    @Test
    void aTombstoneOfUpToOneMebibyteIsStored() {
        String model = "tomb-" + UUID.randomUUID();
        String tombstone = "H4sI" + "A".repeat(CrashReportService.MAX_TOMBSTONE_CHARS - 4);
        assertThat(post(report(model).replace("\"thread\": \"main\"", "\"nativeTombstone\": \"" + tombstone + "\""),
                null, "198.51.100.9")).hasStatus(202);
        assertThat(jdbc.sql("SELECT length(native_tombstone) FROM crash_report WHERE device_model = :m")
                .param("m", model).query(Integer.class).single()).isEqualTo(CrashReportService.MAX_TOMBSTONE_CHARS);

        assertThat(post(report("tomb-over").replace("\"thread\": \"main\"",
                "\"nativeTombstone\": \"" + tombstone + "A\""), null, "198.51.100.9")).hasStatus(400);
    }

    @Test
    void limitsPerAddressPerDeviceAndForAllAnonymousReports() {
        String perAddress = "addr-" + UUID.randomUUID();
        for (int i = 0; i < CrashReportService.MAX_PER_ADDRESS; i++) {
            assertThat(post(report(perAddress), null, "198.51.100.5")).hasStatus(202);
        }
        assertThat(post(report(perAddress), null, "198.51.100.5")).hasStatus(429)
                .bodyJson().extractingPath("$.error").isEqualTo("too_many_requests");

        Device device = enroll("Limit-" + UUID.randomUUID().toString().substring(0, 8));
        String perDevice = "dev-" + UUID.randomUUID();
        for (int i = 0; i < CrashReportService.MAX_PER_DEVICE; i++) {
            assertThat(post(report(perDevice), device.token(), "198.51.100.6")).hasStatus(202);
        }
        assertThat(post(report(perDevice), device.token(), "198.51.100.6")).hasStatus(429);

        service.resetLimits();
        String global = "global-" + UUID.randomUUID();
        for (int i = 0; i < CrashReportService.MAX_ANONYMOUS; i++) {
            assertThat(post(report(global), null, "203.0.113." + (i / CrashReportService.MAX_PER_ADDRESS))).hasStatus(202);
        }
        assertThat(post(report(global), null, "192.0.2.1")).hasStatus(202);
        assertThat(count(global)).isEqualTo(CrashReportService.MAX_ANONYMOUS);
    }

    @Test
    void theAdminSwitchDropsReportsAndTellsTheApp() {
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.crashReports").isEqualTo(true);
        assertThat(mvc.patch().uri("/v1/admin/client-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"crashReportsDisabled\": true}")).hasStatusOk()
                .bodyJson().extractingPath("$.crashReportsDisabled").isEqualTo(true);
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.crashReports").isEqualTo(false);
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.socialVideoMedia").isEqualTo(true);

        String model = "off-" + UUID.randomUUID();
        assertThat(post(report(model), null, "198.51.100.7")).hasStatus(202);
        assertThat(count(model)).isZero();
    }

    @Test
    void removingADevicePersonOrHouseholdDeletesItsReports() {
        Device revoked = enroll("Rev-" + UUID.randomUUID().toString().substring(0, 8));
        Device person = enroll("Per-" + UUID.randomUUID().toString().substring(0, 8));
        String m1 = "rev-" + UUID.randomUUID();
        String m2 = "per-" + UUID.randomUUID();
        assertThat(post(report(m1), revoked.token(), "198.51.100.8")).hasStatus(202);
        assertThat(post(report(m2), person.token(), "198.51.100.8")).hasStatus(202);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/devices/" + revoked.deviceId())).hasStatus(204);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/persons/" + person.personId())).hasStatus(204);
        assertThat(count(m1)).isZero();
        assertThat(count(m2)).isZero();

        String name = "Crash household " + UUID.randomUUID();
        var created = mvc.post().uri("/v1/admin/households").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"%s\"}".formatted(name)).exchange();
        assertThat(created).hasStatus(201);
        String householdId = TestAuth.read(TestAuth.body(created), "$.householdId");
        var enrolled = mvc.post().uri("/v1/admin/enrollments").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"personName\": \"Ania\", \"deviceName\": \"Pixel\", \"householdId\": \"%s\"}"
                        .formatted(householdId))
                .exchange();
        assertThat(enrolled).hasStatus(201);
        String m3 = "home-" + UUID.randomUUID();
        assertThat(post(report(m3), TestAuth.read(TestAuth.body(enrolled), "$.token"), "198.51.100.8")).hasStatus(202);
        assertThat(count(m3)).isOne();
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/households/" + householdId)).hasStatus(204);
        assertThat(count(m3)).isZero();
    }

    @Test
    void reportsPastTheRetentionGo() {
        String old = "old-" + UUID.randomUUID();
        String fresh = "fresh-" + UUID.randomUUID();
        assertThat(post(report(old), null, "198.51.100.9")).hasStatus(202);
        assertThat(post(report(fresh), null, "198.51.100.9")).hasStatus(202);
        jdbc.sql("UPDATE crash_report SET received_at = now() - interval '91 days' WHERE device_model = :m")
                .param("m", old).update();
        service.deleteExpired();
        assertThat(count(old)).isZero();
        assertThat(count(fresh)).isOne();
    }

    @Test
    void theAdminSeesGroupsListsDetailsAndDeletesPerDevice() {
        Device device = enroll("Adm-" + UUID.randomUUID().toString().substring(0, 8));
        String model = "adm-" + UUID.randomUUID();
        assertThat(post(report(model), device.token(), "198.51.100.10")).hasStatus(202);
        assertThat(post(report(model).replace("SourceFile:12", "SourceFile:99"), device.token(), "198.51.100.10"))
                .hasStatus(202);

        var list = admin(HttpMethod.GET, "/v1/admin/crash-reports?deviceId=" + device.deviceId());
        assertThat(list).hasStatusOk().bodyJson().extractingPath("$.length()").isEqualTo(2);
        String body = TestAuth.body(list);
        String fingerprint = TestAuth.read(body, "$[0].fingerprint");
        assertThat((String) TestAuth.read(body, "$[1].fingerprint")).isEqualTo(fingerprint);

        assertThat(admin(HttpMethod.GET, "/v1/admin/crash-reports/groups?buildType=all")).hasStatusOk()
                .bodyJson().extractingPath("$[?(@.fingerprint == '" + fingerprint + "')].devices").asArray().isNotEmpty();
        String id = TestAuth.read(body, "$[0].id");
        assertThat(admin(HttpMethod.GET, "/v1/admin/crash-reports/" + id)).hasStatusOk()
                .bodyJson().extractingPath("$.context.captures[0].sourceUrl").isEqualTo("https://example.com/x");
        assertThat(admin(HttpMethod.GET, "/v1/admin/crash-reports/" + UUID.randomUUID())).hasStatus(404);

        assertThat(admin(HttpMethod.DELETE, "/v1/admin/crash-reports")).hasStatus(400);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/crash-reports?deviceId=" + device.deviceId())).hasStatusOk()
                .bodyJson().extractingPath("$.deleted").isEqualTo(2);
        assertThat(mvc.get().uri("/v1/admin/crash-reports")).hasStatus(401);
    }
}
