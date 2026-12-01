package com.gatar.recipedealer.transcription;

import java.math.BigDecimal;

/** Speech-to-text provider behind {@link TranscriptionService} (the real API, a stub in tests). */
public interface TranscriptionClient {

    /**
     * @param language ISO 639-1 hint, or null to let the model detect it
     */
    Result transcribe(Audio audio, String language) throws TranscriptionException;

    record Audio(byte[] bytes, String fileName, String mediaType) {
    }

    /**
     * @param language     detected or given language, null when the provider does not say
     * @param audioSeconds billed audio length, null when the provider does not say
     */
    record Result(String text, String language, BigDecimal audioSeconds, String model) {
    }

    class TranscriptionException extends Exception {

        public enum Kind {
            /** No API key, provider down or overloaded, timeout: worth trying again later. */
            UNAVAILABLE,
            /** The provider refused this audio (format, length, …). */
            REJECTED
        }

        private final Kind kind;
        private final String type;

        public TranscriptionException(Kind kind, String type, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind;
            this.type = type;
        }

        public Kind kind() {
            return kind;
        }

        /** Short machine-readable reason for the usage row (e.g. {@code http_400}, {@code timeout}). */
        public String type() {
            return type;
        }
    }
}
