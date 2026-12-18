package com.gatar.recipedealer.feedback;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
import com.jayway.jsonpath.JsonPath;

/** Feedback: the switch, validation, the household of the token, limits, deletion, retention, export, admin. */
@IntegrationTest
class FeedbackTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    FeedbackService service;

    @Autowired
    ServerSettings settings;

    @BeforeEach
    void switchOn() {
        service.resetLimits();
        settings.setFeedbackEnabled(true, "test");
    }

    @AfterEach
    void switchOff() {
        settings.setFeedbackEnabled(false, "test");
    }

    private record Device(String token, UUID personId, UUID deviceId, UUID householdId) {
    }

    /** A device in a household of its own (the default household is shared by many tests). */
    private Device ownHousehold(String prefix) {
        String name = prefix + " " + UUID.randomUUID();
        var created = admin(HttpMethod.POST, "/v1/admin/households", "{\"name\": \"%s\"}".formatted(name));
        assertThat(created).hasStatus(201);
        String householdId = TestAuth.read(TestAuth.body(created), "$.householdId");
        var enrolled = admin(HttpMethod.POST, "/v1/admin/enrollments",
                "{\"personName\": \"Ania\", \"deviceName\": \"Pixel\", \"householdId\": \"%s\"}".formatted(householdId));
        assertThat(enrolled).hasStatus(201);
        String body = TestAuth.body(enrolled);
        return new Device(TestAuth.read(body, "$.token"), UUID.fromString(TestAuth.read(body, "$.personId")),
                UUID.fromString(TestAuth.read(body, "$.deviceId")), UUID.fromString(householdId));
    }

    private MvcTestResult send(String token, String json) {
        return mvc.post().uri("/v1/feedback").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(json).exchange();
    }

    private MvcTestResult admin(HttpMethod method, String uri, String json) {
        var request = mvc.method(method).uri(uri).header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic());
        if (json != null) {
            request = request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return request.exchange();
    }

    private int count(String text) {
        return jdbc.sql("SELECT count(*) FROM feedback WHERE text = :t").param("t", text).query(Integer.class).single();
    }

    @Test
    void theAdminSwitchTellsTheAppAndGatesTheEndpoint() {
        Device device = ownHousehold("Feedback switch");
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.feedback").isEqualTo(true);

        assertThat(admin(HttpMethod.PATCH, "/v1/admin/client-settings", "{\"feedbackEnabled\": false}")).hasStatusOk()
                .bodyJson().extractingPath("$.feedbackEnabled").isEqualTo(false);
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.feedback").isEqualTo(false);
        String text = "off " + UUID.randomUUID();
        var refused = send(device.token(), "{\"text\": \"%s\"}".formatted(text));
        assertThat(refused).hasStatus(403);
        assertThat(TestAuth.body(refused)).contains("feedback_disabled");
        assertThat(count(text)).isZero();
        // the other switches are untouched
        assertThat(admin(HttpMethod.GET, "/v1/admin/client-settings", null)).hasStatusOk()
                .bodyJson().extractingPath("$.crashReportsDisabled").isEqualTo(false);
    }

    @Test
    void feedbackIsStoredForTheHouseholdOfTheTokenOnly() {
        Device device = ownHousehold("Feedback store");
        Device other = ownHousehold("Feedback other");
        String text = "Brakuje sortowania po czasie " + UUID.randomUUID();
        var created = send(device.token(), """
                {"text": "  %s  ", "source": "voice", "audioSeconds": 41.25, "appVersion": "2.9.0", "versionCode": 23,
                 "buildType": "release", "language": "pl", "origin": "menu",
                 "householdId": "%s", "personId": "%s"}""".formatted(text, other.householdId(), other.personId()));
        assertThat(created).hasStatus(201);
        String id = TestAuth.read(TestAuth.body(created), "$.feedbackId");

        var row = jdbc.sql("""
                        SELECT household_id, person_id, device_id, source, text, audio_seconds, origin, status
                        FROM feedback WHERE id = :id""").param("id", UUID.fromString(id)).query().singleRow();
        assertThat(row.get("household_id")).isEqualTo(device.householdId());
        assertThat(row.get("person_id")).isEqualTo(device.personId());
        assertThat(row.get("device_id")).isEqualTo(device.deviceId());
        assertThat(row.get("source")).isEqualTo("voice");
        assertThat(row.get("text")).isEqualTo(text);
        assertThat(row.get("audio_seconds").toString()).isEqualTo("41.25");
        assertThat(row.get("origin")).isEqualTo("menu");
        assertThat(row.get("status")).isEqualTo("new");

        // typed feedback keeps no audio length, the source defaults to text
        String typed = "typed " + UUID.randomUUID();
        assertThat(send(device.token(), "{\"text\": \"%s\", \"audioSeconds\": 3}".formatted(typed))).hasStatus(201);
        assertThat(jdbc.sql("SELECT source, audio_seconds FROM feedback WHERE text = :t").param("t", typed).query()
                .singleRow()).containsEntry("source", "text").containsEntry("audio_seconds", null);
    }

    @Test
    void invalidFeedbackIsRejected() {
        Device device = ownHousehold("Feedback invalid");
        assertThat(send(device.token(), "{\"text\": \"   \"}")).hasStatus(400);
        assertThat(send(device.token(), "{}")).hasStatus(400);
        assertThat(send(device.token(), "{\"text\": \"%s\"}".formatted("x".repeat(FeedbackService.MAX_TEXT_CHARS + 1))))
                .hasStatus(400);
        assertThat(send(device.token(), "{\"text\": \"%s\"}".formatted("x".repeat(FeedbackService.MAX_TEXT_CHARS))))
                .hasStatus(201);
        assertThat(send(device.token(), "{\"text\": \"a\", \"source\": \"audio\"}")).hasStatus(400);
        assertThat(send(device.token(), "{\"text\": \"a\", \"origin\": \"home\"}")).hasStatus(400);
        assertThat(send(device.token(), "{\"text\": \"a\", \"source\": \"voice\", \"audioSeconds\": -1}")).hasStatus(400);
        assertThat(mvc.post().uri("/v1/feedback").contentType(MediaType.APPLICATION_JSON).content("{\"text\": \"a\"}"))
                .hasStatus(401);
    }

    @Test
    void oneDeviceSendsAtMostTwentyADay() {
        Device device = ownHousehold("Feedback limit");
        for (int i = 0; i < FeedbackService.MAX_PER_DEVICE; i++) {
            assertThat(send(device.token(), "{\"text\": \"limit %d\"}".formatted(i))).hasStatus(201);
        }
        var refused = send(device.token(), "{\"text\": \"one too many\"}");
        assertThat(refused).hasStatus(429);
        assertThat(TestAuth.body(refused)).contains("feedback_limit_reached");
        assertThat(send(ownHousehold("Feedback limit 2").token(), "{\"text\": \"another device\"}")).hasStatus(201);
    }

    @Test
    void deletingThePersonOrTheHouseholdDeletesItsFeedbackButNotRevokingADevice() {
        Device device = ownHousehold("Feedback delete");
        String kept = "kept " + UUID.randomUUID();
        assertThat(send(device.token(), "{\"text\": \"%s\"}".formatted(kept))).hasStatus(201);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/devices/" + device.deviceId(), null)).hasStatus(204);
        assertThat(count(kept)).isOne();
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/persons/" + device.personId(), null)).hasStatus(204);
        assertThat(count(kept)).isZero();

        Device home = ownHousehold("Feedback household");
        String gone = "gone " + UUID.randomUUID();
        assertThat(send(home.token(), "{\"text\": \"%s\"}".formatted(gone))).hasStatus(201);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/households/" + home.householdId(), null)).hasStatus(204);
        assertThat(count(gone)).isZero();
    }

    @Test
    void feedbackPastTheRetentionGo() {
        Device device = ownHousehold("Feedback retention");
        String old = "old " + UUID.randomUUID();
        String fresh = "fresh " + UUID.randomUUID();
        assertThat(send(device.token(), "{\"text\": \"%s\"}".formatted(old))).hasStatus(201);
        assertThat(send(device.token(), "{\"text\": \"%s\"}".formatted(fresh))).hasStatus(201);
        jdbc.sql("UPDATE feedback SET created_at = now() - interval '181 days' WHERE text = :t").param("t", old).update();
        service.deleteExpired();
        assertThat(count(old)).isZero();
        assertThat(count(fresh)).isOne();
    }

    @Test
    void theHouseholdExportContainsItsFeedbackWithoutTheAdminNote() throws IOException {
        Device device = ownHousehold("Feedback export");
        Device other = ownHousehold("Feedback export other");
        String mine = "mine " + UUID.randomUUID();
        String theirs = "theirs " + UUID.randomUUID();
        var created = send(device.token(), "{\"text\": \"%s\"}".formatted(mine));
        assertThat(created).hasStatus(201);
        assertThat(send(other.token(), "{\"text\": \"%s\"}".formatted(theirs))).hasStatus(201);
        String id = TestAuth.read(TestAuth.body(created), "$.feedbackId");
        assertThat(admin(HttpMethod.PATCH, "/v1/admin/feedback/" + id, "{\"adminNote\": \"secret note\"}")).hasStatusOk();

        var export = admin(HttpMethod.GET, "/v1/admin/households/" + device.householdId() + "/export", null);
        assertThat(export).hasStatusOk();
        String json = exportJson(export.getResponse().getContentAsByteArray());
        assertThat((List<String>) JsonPath.read(json, "$.feedback[*].text")).containsExactly(mine);
        assertThat(json).doesNotContain("secret note").doesNotContain(theirs);
    }

    @Test
    void theAdminListsMarksAnnotatesAndDeletes() {
        Device device = ownHousehold("Feedback admin");
        String text = "admin " + UUID.randomUUID();
        String id = TestAuth.read(TestAuth.body(send(device.token(), "{\"text\": \"%s\"}".formatted(text))), "$.feedbackId");

        var list = admin(HttpMethod.GET, "/v1/admin/feedback?householdId=" + device.householdId(), null);
        assertThat(list).hasStatusOk();
        String body = TestAuth.body(list);
        assertThat((List<String>) JsonPath.read(body, "$[*].text")).containsExactly(text);
        assertThat((List<String>) JsonPath.read(body, "$[*].personName")).containsExactly("Ania");
        assertThat((List<String>) JsonPath.read(body, "$[*].deviceName")).containsExactly("Pixel");
        assertThat(TestAuth.body(admin(HttpMethod.GET, "/v1/admin/feedback/counts", null))).contains("newCount");

        assertThat(admin(HttpMethod.PATCH, "/v1/admin/feedback/" + id, "{\"status\": \"done\", \"adminNote\": \"fixed\"}"))
                .hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("done");
        assertThat(admin(HttpMethod.PATCH, "/v1/admin/feedback/" + id, "{\"status\": \"later\"}")).hasStatus(400);
        assertThat(admin(HttpMethod.PATCH, "/v1/admin/feedback/" + id, "{}")).hasStatus(400);
        assertThat(admin(HttpMethod.GET, "/v1/admin/feedback?status=done&householdId=" + device.householdId(), null))
                .hasStatusOk().bodyJson().extractingPath("$[0].adminNote").isEqualTo("fixed");
        assertThat(admin(HttpMethod.GET, "/v1/admin/feedback?status=new&householdId=" + device.householdId(), null))
                .hasStatusOk().bodyJson().extractingPath("$.length()").isEqualTo(0);
        assertThat(admin(HttpMethod.PATCH, "/v1/admin/feedback/" + UUID.randomUUID(), "{\"status\": \"read\"}"))
                .hasStatus(404);

        assertThat(admin(HttpMethod.DELETE, "/v1/admin/feedback/" + id, null)).hasStatusOk();
        assertThat(count(text)).isZero();
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/feedback/" + id, null)).hasStatus(404);

        assertThat(send(device.token(), "{\"text\": \"a\"}")).hasStatus(201);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/feedback?householdId=" + device.householdId(), null))
                .hasStatusOk().bodyJson().extractingPath("$.deleted").isEqualTo(1);
        assertThat(admin(HttpMethod.DELETE, "/v1/admin/feedback", null)).hasStatus(400);
        assertThat(mvc.get().uri("/v1/admin/feedback")).hasStatus(401);
    }

    private static String exportJson(byte[] zip) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                if (entry.getName().equals("export.json")) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("no export.json");
    }
}
