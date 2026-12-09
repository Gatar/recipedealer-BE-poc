package com.gatar.recipedealer.auth;

/**
 * A login someone just proved (Google ID token or e-mail code): what a ticket stands for.
 *
 * @param kind         {@code google} or {@code email}
 * @param googleSub    Google's account id (never changes); null for e-mail
 * @param email        the address as given (Google: from the token)
 * @param emailKey     {@link EmailAddresses#key}
 * @param hostedDomain Google Workspace domain ({@code hd}); null otherwise
 */
public record VerifiedIdentity(String kind, String googleSub, String email, String emailKey, String hostedDomain) {

    public static final String GOOGLE = "google";
    public static final String EMAIL = "email";

    public static VerifiedIdentity email(String address) {
        return new VerifiedIdentity(EMAIL, null, address, EmailAddresses.key(address), null);
    }

    public boolean google() {
        return GOOGLE.equals(kind);
    }
}
