package com.gatar.recipedealer.transcription;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import com.gatar.recipedealer.transcription.TranscriptionClient.TranscriptionException.Kind;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mistral's speech-to-text endpoint ({@code POST /v1/audio/transcriptions}, multipart {@code model}, {@code file},
 * optional {@code language}). Answer: {@code text}, {@code language} (often null), {@code usage.prompt_audio_seconds}.
 */
public class MistralTranscriptionClient implements TranscriptionClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TranscriptionProperties properties;
    private final HttpClient http;

    public MistralTranscriptionClient(TranscriptionProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public Result transcribe(Audio audio, String language) throws TranscriptionException {
        String boundary = "rd-" + UUID.randomUUID();
        var request = HttpRequest.newBuilder(URI.create(properties.url()))
                .timeout(properties.timeout())
                .header("Authorization", "Bearer " + properties.apiKey())
                .header("Accept", "application/json")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, properties.model(), audio, language)))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new TranscriptionException(Kind.UNAVAILABLE, "timeout", "transcription timed out", e);
        } catch (IOException e) {
            throw new TranscriptionException(Kind.UNAVAILABLE, "io", "transcription request failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TranscriptionException(Kind.UNAVAILABLE, "interrupted", "transcription interrupted", e);
        }
        int status = response.statusCode();
        if (status != 200) {
            // 401/402/403: our key or billing; 429/5xx: the provider. Both say nothing about the audio.
            boolean ours = status == 401 || status == 402 || status == 403 || status == 429 || status >= 500;
            throw new TranscriptionException(ours ? Kind.UNAVAILABLE : Kind.REJECTED, "http_" + status,
                    "provider answered " + status + ": " + abbreviate(response.body()), null);
        }
        try {
            JsonNode json = JSON.readTree(response.body());
            String text = json.path("text").asString("");
            String detected = json.path("language").isString() ? json.path("language").asString() : null;
            JsonNode seconds = json.path("usage").path("prompt_audio_seconds");
            String model = json.path("model").isString() ? json.path("model").asString() : properties.model();
            return new Result(text.strip(), detected, seconds.isNumber() ? seconds.decimalValue() : null, model);
        } catch (JacksonException e) {
            throw new TranscriptionException(Kind.UNAVAILABLE, "bad_response", "unreadable provider answer", e);
        }
    }

    static byte[] multipart(String boundary, String model, Audio audio, String language) {
        var out = new ByteArrayOutputStream(audio.bytes().length + 1024);
        text(out, boundary, "model", model);
        if (language != null) {
            text(out, boundary, "language", language);
        }
        write(out, "--" + boundary + "\r\n");
        write(out, "Content-Disposition: form-data; name=\"file\"; filename=\"" + audio.fileName() + "\"\r\n");
        write(out, "Content-Type: " + audio.mediaType() + "\r\n\r\n");
        out.writeBytes(audio.bytes());
        write(out, "\r\n--" + boundary + "--\r\n");
        return out.toByteArray();
    }

    private static void text(ByteArrayOutputStream out, String boundary, String name, String value) {
        write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n");
    }

    private static void write(ByteArrayOutputStream out, String s) {
        out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String abbreviate(String body) {
        String s = body == null ? "" : body.replaceAll("\\s+", " ").strip();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
