package com.gatar.recipedealer.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.common.Hashing;
import com.jayway.jsonpath.JsonPath;

@IntegrationTest
class EnrollmentAndTokenAuthTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    AdminAuthRateLimiter rateLimiter;

    @BeforeEach
    void resetRateLimit() {
        rateLimiter.reset();
    }

    private String json(MvcTestResult result) {
        return TestAuth.body(result);
    }

    @Test
    void enrollmentReturnsTokenOnceAndStoresOnlyItsHash() {
        var result = TestAuth.enrollRequest(mvc, "Ania", "Pixel 9");
        assertThat(result).hasStatus(201);
        String body = json(result);
        String token = JsonPath.read(body, "$.token");
        UUID deviceId = UUID.fromString(JsonPath.read(body, "$.deviceId"));

        assertThat(token).startsWith("rd_").hasSize(3 + 43);
        byte[] storedHash = jdbc.sql("SELECT token_hash FROM device_token WHERE id = :id").param("id", deviceId)
                .query(byte[].class).single();
        assertThat(storedHash).isEqualTo(Hashing.sha256(token));
        // the plain token appears nowhere in the device's row (a LIKE '%rd_%' over every hash matched random bytes)
        assertThat(jdbc.sql("SELECT count(*) FROM device_token d WHERE id = :id AND position(:token IN row_to_json(d)::text) > 0")
                .param("id", deviceId).param("token", token).query(Long.class).single()).isZero();
    }

    @Test
    void enrollingAPersonIdAddsADeviceOfThatPerson() {
        String first = json(TestAuth.enrollRequest(mvc, "Tablet", "kitchen"));
        String personId = JsonPath.read(first, "$.personId");
        var second = mvc.post().uri("/v1/admin/enrollments").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"personId\": \"%s\", \"deviceName\": \"kitchen-2\"}".formatted(personId)).exchange();
        assertThat(second).hasStatus(201);

        assertThat((String) JsonPath.read(json(second), "$.personId")).isEqualTo(personId);
        assertThat((String) JsonPath.read(json(second), "$.deviceId")).isNotEqualTo(JsonPath.read(first, "$.deviceId"));
        // an enrolled device has no restore key yet: the app registers one
        String me = json(mvc.get().uri("/v1/me").header(HttpHeaders.AUTHORIZATION,
                TestAuth.bearer(JsonPath.read(json(second), "$.token"))).exchange());
        assertThat((Boolean) JsonPath.read(me, "$.restoreKey")).isFalse();
    }

    @Test
    void enrollingTheSameNameTwiceMakesTwoPersonsWithWorkingTokens() {
        String person = "Device " + UUID.randomUUID().toString().substring(0, 8);
        String first = json(TestAuth.enrollRequest(mvc, person, "kitchen"));
        String second = json(TestAuth.enrollRequest(mvc, person, "kitchen"));

        assertThat((String) JsonPath.read(second, "$.personId")).isNotEqualTo(JsonPath.read(first, "$.personId"));
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(JsonPath.read(first, "$.token"))))
                .hasStatusOk();
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(JsonPath.read(second, "$.token"))))
                .hasStatusOk();
    }

    @Test
    void enrollmentNeedsExactlyOneOfPersonIdAndPersonName() {
        assertThat(mvc.post().uri("/v1/admin/enrollments").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"deviceName\": \"x\"}")).hasStatus(400);
        assertThat(mvc.post().uri("/v1/admin/enrollments").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"personId\": \"%s\", \"deviceName\": \"x\"}".formatted(UUID.randomUUID()))).hasStatus(404);
    }

    @Test
    void enrollmentValidatesBody() {
        assertThat(TestAuth.enrollRequest(mvc, " ", "phone")).hasStatus(400)
                .bodyJson().extractingPath("$.error").isEqualTo("invalid_request");
    }

    @Test
    void adminEndpointsRejectWrongOrMissingCredentials() {
        assertThat(mvc.get().uri("/v1/admin/devices")).hasStatus(401);
        assertThat(mvc.get().uri("/v1/admin/devices").header(HttpHeaders.AUTHORIZATION, TestAuth.basic("admin", "wrong")))
                .hasStatus(401);
    }

    @Test
    void deviceTokenDoesNotGrantAdminAccess() {
        String token = TestAuth.enroll(mvc, "Bartek", "phone");
        assertThat(mvc.get().uri("/v1/admin/devices").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)))
                .hasStatus(401);
    }

    @Test
    void unknownOrMalformedTokensAreRejected() {
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer("rd_unknown")))
                .hasStatus(401);
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer("garbage")))
                .hasStatus(401);
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()))
                .hasStatus(401);
    }

    @Test
    void tokenUseUpdatesLastUsedAtAndDevicesAreListed() {
        String body = json(TestAuth.enrollRequest(mvc, "Ola", "Galaxy"));
        String token = JsonPath.read(body, "$.token");
        String deviceId = JsonPath.read(body, "$.deviceId");

        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))).hasStatusOk();

        var devices = mvc.get().uri("/v1/admin/devices").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
        assertThat(devices).hasStatusOk();
        String list = json(devices);
        assertThat((List<String>) JsonPath.read(list, "$[?(@.deviceId == '" + deviceId + "')].lastUsedAt")).hasSize(1)
                .doesNotContainNull();
        assertThat((List<String>) JsonPath.read(list, "$[?(@.deviceId == '" + deviceId + "')].personName"))
                .containsExactly("Ola");
    }

    @Test
    void revokedTokenIsRejected() {
        String body = json(TestAuth.enrollRequest(mvc, "Kasia", "phone"));
        String token = JsonPath.read(body, "$.token");
        String deviceId = JsonPath.read(body, "$.deviceId");
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))).hasStatusOk();

        assertThat(mvc.delete().uri("/v1/admin/devices/{id}", deviceId).header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()))
                .hasStatus(204);

        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))).hasStatus(401)
                .bodyJson().extractingPath("$.error").isEqualTo("device_revoked");
        assertThat(mvc.delete().uri("/v1/admin/devices/{id}", UUID.randomUUID()).header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()))
                .hasStatus(404);
    }

    @Test
    void fiveFailedAdminLoginsBlockAllAdminRequests() {
        for (int i = 0; i < AdminAuthRateLimiter.MAX_FAILURES_PER_HOUR; i++) {
            assertThat(mvc.get().uri("/v1/admin/devices").header(HttpHeaders.AUTHORIZATION, TestAuth.basic("admin", "wrong-" + i)))
                    .hasStatus(401);
        }

        var blocked = mvc.get().uri("/v1/admin/devices").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
        assertThat(blocked).hasStatus(429).hasHeader(HttpHeaders.RETRY_AFTER, blocked.getResponse().getHeader(HttpHeaders.RETRY_AFTER));
        assertThat(Long.parseLong(blocked.getResponse().getHeader(HttpHeaders.RETRY_AFTER))).isPositive();
    }

    @Test
    void successfulAdminLoginsDoNotCountTowardsTheLimit() {
        for (int i = 0; i < AdminAuthRateLimiter.MAX_FAILURES_PER_HOUR + 2; i++) {
            assertThat(mvc.get().uri("/v1/admin/devices").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())).hasStatusOk();
        }
    }
}
