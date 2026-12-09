package com.gatar.recipedealer;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.jayway.jsonpath.JsonPath;

/** Helpers for authenticated requests in integration tests. */
public final class TestAuth {

    private TestAuth() {
    }

    public static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    public static String adminBasic() {
        return basic(TestcontainersConfiguration.ADMIN_USERNAME, TestcontainersConfiguration.ADMIN_PASSWORD);
    }

    public static String bearer(String token) {
        return "Bearer " + token;
    }

    /** Admin enrollment of a new person with its first device in the default household. */
    public static MvcTestResult enrollRequest(MockMvcTester mvc, String personName, String deviceName) {
        return mvc.post().uri("/v1/admin/enrollments")
                .header(HttpHeaders.AUTHORIZATION, adminBasic())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"personName\":\"%s\",\"deviceName\":\"%s\"}".formatted(personName, deviceName))
                .exchange();
    }

    /** Enrolls a device of a new person in the default household and returns its bearer token. */
    public static String enroll(MockMvcTester mvc, String personName, String deviceName) {
        var result = enrollRequest(mvc, personName, deviceName);
        assertThat(result).hasStatus(201);
        return JsonPath.read(body(result), "$.token");
    }

    /** An address of the test domain (no MX check, no mail; test tickets). */
    public static String testEmail(String local) {
        return local.toLowerCase(Locale.ROOT) + "@test.recipedealer.com";
    }

    /** A login ticket for a test-domain address (the stage test path). */
    public static String ticket(MockMvcTester mvc, String email) {
        var result = mvc.post().uri("/v1/admin/test-tickets")
                .header(HttpHeaders.AUTHORIZATION, adminBasic())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\"}".formatted(email))
                .exchange();
        assertThat(result).hasStatus(200);
        return JsonPath.read(body(result), "$.ticket");
    }

    /** {@code POST /v1/auth/sessions} with a JSON body. */
    public static MvcTestResult session(MockMvcTester mvc, String json) {
        return mvc.post().uri("/v1/auth/sessions").contentType(MediaType.APPLICATION_JSON).content(json).exchange();
    }

    /** A new household founded by the test address; returns the session body (token, restoreSecret, me). */
    public static String found(MockMvcTester mvc, String email, String personName) {
        var result = session(mvc, "{\"ticket\": \"%s\", \"personName\": \"%s\", \"deviceName\": \"Pixel\", \"deviceModel\": \"Pixel 9\"}"
                .formatted(ticket(mvc, email), personName));
        assertThat(result).hasStatus(201);
        return body(result);
    }

    /** A pairing code of the device's person. */
    public static String pairingCode(MockMvcTester mvc, String token) {
        var result = send(mvc, HttpMethod.POST, "/v1/household/pairing-codes", token, null);
        assertThat(result).hasStatus(201);
        return JsonPath.read(body(result), "$.code");
    }

    /** Joins with a pairing code as a new person; returns the session body. */
    public static String pair(MockMvcTester mvc, String code, String personName, String deviceName) {
        var result = pairRequest(mvc, "{\"code\": \"%s\", \"personName\": \"%s\", \"deviceName\": \"%s\"}"
                .formatted(code, personName, deviceName));
        assertThat(result).hasStatus(201);
        return body(result);
    }

    public static MvcTestResult pairRequest(MockMvcTester mvc, String json) {
        return mvc.post().uri("/v1/auth/pair").contentType(MediaType.APPLICATION_JSON).content(json).exchange();
    }

    /** A request with the device token and an optional JSON body. */
    public static MvcTestResult send(MockMvcTester mvc, HttpMethod method, String uri, String token, String json) {
        var request = mvc.method(method).uri(uri).header(HttpHeaders.AUTHORIZATION, bearer(token));
        if (json != null) {
            request = request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return request.exchange();
    }

    public static <T> T read(String json, String path) {
        return JsonPath.read(json, path);
    }

    public static String body(MvcTestResult result) {
        try {
            return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
