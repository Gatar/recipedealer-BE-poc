package com.gatar.recipedealer.transcription;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.household.LlmBudget;
import com.gatar.recipedealer.transcription.TranscriptionClient.Audio;
import com.gatar.recipedealer.transcription.TranscriptionClient.Result;
import com.gatar.recipedealer.transcription.TranscriptionClient.TranscriptionException;
import com.gatar.recipedealer.web.ApiException;

/**
 * Speech-to-text for the phone: the audio of a social video goes to the provider, the text comes back, nothing is
 * stored but a usage row ({@code transcription}) that counts towards the household's monthly AI budget.
 */
@Service
public class TranscriptionService {

    private static final Logger log = LoggerFactory.getLogger(TranscriptionService.class);
    private static final Set<String> VIDEO_TYPES = Set.of("video/mp4", "video/webm");

    public record Transcript(String text, String language, BigDecimal audioSeconds) {
    }

    private final TranscriptionClient client;
    private final TranscriptionProperties properties;
    private final LlmBudget budget;
    private final JdbcClient jdbc;

    public TranscriptionService(TranscriptionClient client, TranscriptionProperties properties, LlmBudget budget,
                                JdbcClient jdbc) {
        this.client = client;
        this.properties = properties;
        this.budget = budget;
        this.jdbc = jdbc;
    }

    public Transcript transcribe(UUID householdId, byte[] bytes, String fileName, String mediaType, String language) {
        if (bytes.length == 0) {
            throw ApiException.badRequest("part 'audio' is empty");
        }
        if (bytes.length > properties.maxBytes()) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "audio_too_large",
                    "audio is limited to " + properties.maxBytes() + " bytes");
        }
        String type = mediaType == null ? "" : mediaType.toLowerCase().split(";")[0].strip();
        if (!type.startsWith("audio/") && !VIDEO_TYPES.contains(type)) {
            throw ApiException.badRequest("part 'audio' must be audio/* (or video/mp4, video/webm), got '" + type + "'");
        }
        if (language != null && !language.matches("[a-z]{2}")) {
            throw ApiException.badRequest("language must be an ISO 639-1 code like 'pl'");
        }
        if (budget.exhausted(householdId)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "llm_budget_exceeded",
                    "the household's monthly AI budget is used up");
        }
        long started = System.nanoTime();
        try {
            Result result = client.transcribe(new Audio(bytes, safeName(fileName, type), type), language);
            BigDecimal cost = result.audioSeconds() == null ? null
                    : result.audioSeconds().multiply(properties.pricePerMinute())
                            .divide(BigDecimal.valueOf(60), MathContext.DECIMAL64).setScale(6, RoundingMode.HALF_UP);
            record(householdId, "succeeded", result.model(), bytes.length, result.audioSeconds(), null, null, started, cost);
            return new Transcript(result.text(), result.language(), result.audioSeconds());
        } catch (TranscriptionException e) {
            record(householdId, "failed", properties.model(), bytes.length, null, e.type(), e.getMessage(), started, null);
            log.warn("Transcription failed ({}): {}", e.type(), e.getMessage());
            if (e.kind() == TranscriptionException.Kind.REJECTED) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "transcription_rejected",
                        "the audio could not be transcribed");
            }
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "transcription_unavailable",
                    "transcription is not available right now");
        }
    }

    private void record(UUID householdId, String status, String model, long bytes, BigDecimal seconds, String errorType,
                        String error, long started, BigDecimal cost) {
        jdbc.sql("""
                        INSERT INTO transcription (id, household_id, status, model, audio_bytes, audio_seconds, error_type,
                                                   error, latency_ms, cost_usd)
                        VALUES (:id, :household, :status, :model, :bytes, :seconds, :errorType, :error, :latency, :cost)""")
                .param("id", Ids.newId()).param("household", householdId).param("status", status)
                .param("model", model).param("bytes", bytes).param("seconds", seconds)
                .param("errorType", errorType).param("error", error)
                .param("latency", (System.nanoTime() - started) / 1_000_000).param("cost", cost)
                .update();
    }

    /** The provider guesses the format from the file name; never pass the phone's name through. */
    private static String safeName(String fileName, String type) {
        String ext = fileName != null && fileName.matches(".*\\.[A-Za-z0-9]{2,4}") ? fileName.substring(fileName.lastIndexOf('.'))
                : switch (type) {
                    case "audio/mpeg" -> ".mp3";
                    case "audio/wav", "audio/x-wav" -> ".wav";
                    case "audio/ogg" -> ".ogg";
                    case "audio/webm", "video/webm" -> ".webm";
                    case "video/mp4" -> ".mp4";
                    default -> ".m4a";
                };
        return "audio" + ext.toLowerCase();
    }
}
