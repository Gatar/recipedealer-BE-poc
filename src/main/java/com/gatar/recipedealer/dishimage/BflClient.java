package com.gatar.recipedealer.dishimage;

import java.math.BigDecimal;

/** Black Forest Labs (FLUX) text-to-image as the application uses it; tests replace it with a stub. */
public interface BflClient {

    /**
     * Generates one image and downloads it (the signed result URL lives 10 minutes).
     *
     * @return the image bytes (JPEG), the cost in credits from the submit response (null if not reported)
     */
    Image generate(Request request) throws BflException;

    record Request(String model, String prompt, int width, int height, long seed) {
    }

    record Image(byte[] bytes, String mediaType, BigDecimal credits, long latencyMs) {
    }

    /** {@code kind}: what the caller should do about it. */
    final class BflException extends Exception {

        public enum Kind {
            /** Retry later (5xx, 429, 503 over capacity, timeouts, network). */
            TRANSIENT,
            /** The account cannot generate (401, 402 no credits, 403): pause all generation. */
            UNAVAILABLE,
            /** The provider's moderation refused the prompt or the output: never retry this key. */
            MODERATED,
            /** Other 4xx, invalid answers: this key failed. */
            REJECTED
        }

        private final Kind kind;
        private final BigDecimal credits;

        public BflException(Kind kind, String message, BigDecimal credits) {
            super(message);
            this.kind = kind;
            this.credits = credits;
        }

        public Kind kind() {
            return kind;
        }

        /** Credits charged before the failure (a submitted task that then failed), or null. */
        public BigDecimal credits() {
            return credits;
        }
    }
}
