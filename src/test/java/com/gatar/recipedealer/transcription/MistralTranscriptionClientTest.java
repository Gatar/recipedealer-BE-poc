package com.gatar.recipedealer.transcription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.gatar.recipedealer.transcription.TranscriptionClient.Audio;
import com.gatar.recipedealer.transcription.TranscriptionClient.TranscriptionException;
import com.sun.net.httpserver.HttpServer;

/** The Mistral client against a local HTTP server: request shape, answer parsing, error kinds. */
class MistralTranscriptionClientTest {

    HttpServer server;
    final AtomicReference<String> requestBody = new AtomicReference<>();
    final AtomicReference<String> auth = new AtomicReference<>();
    int status;
    String answer;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/audio/transcriptions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private MistralTranscriptionClient client() {
        return new MistralTranscriptionClient(new TranscriptionProperties("secret-key",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/audio/transcriptions",
                "voxtral-mini-transcribe-latest", new BigDecimal("0.0035"), Duration.ofSeconds(5), 1000));
    }

    private static Audio audio() {
        return new Audio("AUDIO-BYTES".getBytes(StandardCharsets.US_ASCII), "audio.m4a", "audio/mp4");
    }

    @Test
    void sendsModelLanguageAndFileAndReadsTheAnswer() throws Exception {
        status = 200;
        answer = """
                {"model":"voxtral-mini-transcribe-3-0","text":"  Two cups of flour. ","language":null,"segments":[],
                 "usage":{"prompt_audio_seconds":25.8,"prompt_tokens":4,"total_tokens":420}}""";

        var result = client().transcribe(audio(), "en");

        assertThat(result.text()).isEqualTo("Two cups of flour.");
        assertThat(result.language()).isNull();
        assertThat(result.audioSeconds()).isEqualByComparingTo("25.8");
        assertThat(result.model()).isEqualTo("voxtral-mini-transcribe-3-0");
        assertThat(auth.get()).isEqualTo("Bearer secret-key");
        assertThat(requestBody.get())
                .contains("name=\"model\"\r\n\r\nvoxtral-mini-transcribe-latest\r\n")
                .contains("name=\"language\"\r\n\r\nen\r\n")
                .contains("name=\"file\"; filename=\"audio.m4a\"\r\nContent-Type: audio/mp4\r\n\r\nAUDIO-BYTES\r\n");
    }

    @Test
    void leavesTheLanguageOutWhenNotGiven() throws Exception {
        status = 200;
        answer = "{\"text\":\"x\"}";

        var result = client().transcribe(audio(), null);

        assertThat(requestBody.get()).doesNotContain("name=\"language\"");
        assertThat(result.audioSeconds()).isNull();
        assertThat(result.model()).isEqualTo("voxtral-mini-transcribe-latest");
    }

    @Test
    void classifiesErrors() {
        answer = "{\"message\":\"nope\"}";
        status = 400;
        assertThatThrownBy(() -> client().transcribe(audio(), null)).isInstanceOfSatisfying(TranscriptionException.class,
                e -> {
                    assertThat(e.kind()).isEqualTo(TranscriptionException.Kind.REJECTED);
                    assertThat(e.type()).isEqualTo("http_400");
                });
        for (int unavailable : new int[] {401, 429, 503}) {
            status = unavailable;
            assertThatThrownBy(() -> client().transcribe(audio(), null)).isInstanceOfSatisfying(
                    TranscriptionException.class, e -> assertThat(e.kind()).isEqualTo(TranscriptionException.Kind.UNAVAILABLE));
        }
    }
}
