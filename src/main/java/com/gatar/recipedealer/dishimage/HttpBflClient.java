package com.gatar.recipedealer.dishimage;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * FLUX over HTTP: {@code POST {base}/v1/{model}} with {@code x-key}, then polling the {@code polling_url} of the answer
 * (another host than the base, e.g. {@code api.eu9.bfl.ai}) until {@code Ready}, then downloading the signed
 * {@code result.sample} at once. The key goes only to https hosts under {@code bfl.ai}; the signed URL is fetched
 * without it. In-progress statuses vary ({@code Pending}, {@code Reasoning}, …): only final ones end the polling.
 */
public class HttpBflClient implements BflClient {

    private static final Set<String> FAILED = Set.of("Error", "Failed", "Task not found");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http;
    private final JsonMapper json;
    private final String baseUrl;
    private final String apiKey;
    private final Duration timeout;
    private final Duration pollEvery;

    public HttpBflClient(HttpClient http, JsonMapper json, String baseUrl, String apiKey, Duration timeout,
                         Duration pollEvery) {
        this.http = http;
        this.json = json;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.timeout = timeout;
        this.pollEvery = pollEvery;
        requireBflHost(this.baseUrl);
    }

    /** True for {@code https://bfl.ai/…} and {@code https://<anything>.bfl.ai/…}, nothing else. */
    static boolean isBflHost(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getUserInfo() != null) {
                return false;
            }
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("bfl.ai") || host.endsWith(".bfl.ai");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void requireBflHost(String url) {
        if (!isBflHost(url)) {
            throw new IllegalArgumentException("not a https bfl.ai URL: " + url);
        }
    }

    @Override
    public Image generate(Request request) throws BflException {
        long started = System.nanoTime();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", request.prompt());
        body.put("width", request.width());
        body.put("height", request.height());
        body.put("seed", request.seed());
        body.put("output_format", "jpeg");
        HttpResponse<byte[]> submitted = send(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/" + request.model()))
                .timeout(REQUEST_TIMEOUT)
                .header("x-key", apiKey)
                .header("accept", "application/json")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build(), null);
        failOnStatus(submitted, null);
        JsonNode submit = parse(submitted.body(), null);
        BigDecimal credits = submit.path("cost").isNumber() ? submit.path("cost").decimalValue() : null;
        String pollingUrl = submit.path("polling_url").asString("");
        if (!isBflHost(pollingUrl)) {
            throw new BflException(BflException.Kind.REJECTED, "polling_url is not a bfl.ai https URL: " + pollingUrl,
                    credits);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode result;
        while (true) {
            sleep(credits);
            HttpResponse<byte[]> polled = send(HttpRequest.newBuilder(URI.create(pollingUrl))
                    .timeout(REQUEST_TIMEOUT)
                    .header("x-key", apiKey)
                    .header("accept", "application/json")
                    .GET()
                    .build(), credits);
            failOnStatus(polled, credits);
            result = parse(polled.body(), credits);
            String status = result.path("status").asString("");
            if (status.equals("Ready")) {
                break;
            }
            if (status.contains("Moderated")) {
                throw new BflException(BflException.Kind.MODERATED, "content moderated: " + status, credits);
            }
            if (FAILED.contains(status)) {
                throw new BflException(BflException.Kind.REJECTED, "generation " + status + ": "
                        + truncate(result.path("details").toString()), credits);
            }
            if (System.nanoTime() > deadline) {
                throw new BflException(BflException.Kind.TRANSIENT, "generation not ready after " + timeout, credits);
            }
        }
        String sample = result.path("result").path("sample").asString("");
        if (!sample.startsWith("https://")) {
            throw new BflException(BflException.Kind.REJECTED, "no https result URL", credits);
        }
        // The signed URL carries its own authorization: never send the key there.
        HttpResponse<byte[]> image = send(HttpRequest.newBuilder(URI.create(sample)).timeout(REQUEST_TIMEOUT).GET().build(),
                credits);
        if (image.statusCode() != 200 || image.body().length == 0) {
            throw new BflException(BflException.Kind.TRANSIENT, "image download answered " + image.statusCode(), credits);
        }
        String mediaType = image.headers().firstValue("content-type").map(t -> t.split(";")[0].trim())
                .orElse("image/jpeg");
        return new Image(image.body(), mediaType, credits, (System.nanoTime() - started) / 1_000_000);
    }

    private HttpResponse<byte[]> send(HttpRequest request, BigDecimal credits) throws BflException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpTimeoutException e) {
            throw new BflException(BflException.Kind.TRANSIENT, "timeout: " + request.uri().getHost(), credits);
        } catch (IOException e) {
            throw new BflException(BflException.Kind.TRANSIENT, "network error for " + request.uri().getHost() + ": " + e,
                    credits);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BflException(BflException.Kind.TRANSIENT, "interrupted", credits);
        }
    }

    private void sleep(BigDecimal credits) throws BflException {
        try {
            Thread.sleep(pollEvery);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BflException(BflException.Kind.TRANSIENT, "interrupted", credits);
        }
    }

    private static void failOnStatus(HttpResponse<byte[]> response, BigDecimal credits) throws BflException {
        int status = response.statusCode();
        if (status == 200) {
            return;
        }
        String message = "BFL answered " + status + ": " + truncate(new String(response.body()));
        BflException.Kind kind;
        if (status == 401 || status == 402 || status == 403) {
            kind = BflException.Kind.UNAVAILABLE;
        } else if (status == 408 || status == 429 || status >= 500) {
            kind = BflException.Kind.TRANSIENT;
        } else {
            kind = BflException.Kind.REJECTED;
        }
        throw new BflException(kind, message, credits);
    }

    private JsonNode parse(byte[] body, BigDecimal credits) throws BflException {
        try {
            JsonNode node = json.readTree(body);
            if (node == null || !node.isObject()) {
                throw new BflException(BflException.Kind.REJECTED, "answer is not a JSON object", credits);
            }
            return node;
        } catch (JacksonException e) {
            throw new BflException(BflException.Kind.REJECTED, "answer is not JSON", credits);
        }
    }

    private static String truncate(String text) {
        return text.length() > 300 ? text.substring(0, 300) : text;
    }
}
