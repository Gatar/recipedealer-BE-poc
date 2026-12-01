package com.gatar.recipedealer.transcription;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.gatar.recipedealer.transcription.TranscriptionClient.TranscriptionException;

@Configuration
@EnableConfigurationProperties(TranscriptionProperties.class)
public class TranscriptionConfig {

    private static final Logger log = LoggerFactory.getLogger(TranscriptionConfig.class);

    /** Without a key there is no client: every call fails as unavailable (503 to the phone). */
    @Bean
    TranscriptionClient transcriptionClient(TranscriptionProperties properties) {
        if (!properties.enabled()) {
            log.warn("MISTRAL_API_KEY is not set: transcription is disabled, POST /v1/transcriptions answers 503");
            return (audio, language) -> {
                throw new TranscriptionException(TranscriptionException.Kind.UNAVAILABLE, "no_api_key",
                        "MISTRAL_API_KEY is not set", null);
            };
        }
        return new MistralTranscriptionClient(properties);
    }
}
