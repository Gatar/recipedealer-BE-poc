package com.gatar.recipedealer.transcription;

import java.math.BigDecimal;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Speech-to-text (Mistral Voxtral). Without {@code apiKey} transcription is disabled: the endpoint answers 503.
 *
 * @param pricePerMinute USD per minute of audio, for the household's AI budget
 * @param maxBytes       largest audio file accepted from the phone
 */
@ConfigurationProperties("recipedealer.transcription")
public record TranscriptionProperties(
        String apiKey,
        @DefaultValue("https://api.mistral.ai/v1/audio/transcriptions") String url,
        @DefaultValue("voxtral-mini-transcribe-latest") String model,
        @DefaultValue("0.0035") BigDecimal pricePerMinute,
        @DefaultValue("90s") Duration timeout,
        @DefaultValue("15000000") long maxBytes) {

    public boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }
}
