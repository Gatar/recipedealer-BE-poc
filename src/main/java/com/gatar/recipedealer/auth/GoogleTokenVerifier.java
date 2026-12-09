package com.gatar.recipedealer.auth;

/** Verifies a Google ID token (signature, issuer, audience, expiry) and returns its claims; tests replace it. */
public interface GoogleTokenVerifier {

    /**
     * @param emailVerified Google's {@code email_verified}
     * @param hostedDomain  {@code hd} (Google Workspace), else null
     */
    record Claims(String sub, String email, boolean emailVerified, String hostedDomain, String nonce) {
    }

    /** Throws {@link InvalidTokenException} for a token that does not verify. */
    Claims verify(String idToken);

    class InvalidTokenException extends RuntimeException {

        public InvalidTokenException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
