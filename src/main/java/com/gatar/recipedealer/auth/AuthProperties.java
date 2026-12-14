package com.gatar.recipedealer.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Logins and devices ({@code recipedealer.auth}, docs/accounts-simplification.md §4–§7, §10).
 *
 * @param secret               server secret (at least 32 characters, {@code AUTH_SECRET}): HMAC of Google nonces, e-mail
 *                             codes and the free AI trace; changing it invalidates codes in flight and resets the trace
 * @param publicUrl            the website the pairing QR and the e-mail links point to ({@code PUBLIC_URL})
 * @param googleClientId       the web OAuth client: the audience of Google ID tokens; empty disables Google sign-in
 * @param testTickets          stage only: {@code POST /v1/admin/test-tickets} and no MX check / no mail for
 *                             {@code testDomain}
 * @param mailsPerHour         e-mails with a code per address within an hour (and {@code mailsPerDay} within 24 h)
 * @param wrongCodesPerDay     wrong codes per address within 24 h; then every code of the address is void
 * @param mailsPerAddressHour  e-mails per client address (IPv6 /64) within an hour; {@code mailsPerNetworkHour} per
 *                             IPv4 /24 or IPv6 /48
 * @param reviewEmail          the Google Play reviewers' address ({@code AUTH_REVIEW_EMAIL}): no mail, no MX check,
 *                             the code is {@code reviewCode} ({@code AUTH_REVIEW_CODE}, 6 digits) while the admin switch
 *                             is on; both empty = no reviewer login
 */
@ConfigurationProperties("recipedealer.auth")
public record AuthProperties(String secret,
                             @DefaultValue("https://recipedealer.com") String publicUrl,
                             String googleClientId,
                             @DefaultValue("https://www.googleapis.com/oauth2/v3/certs") String googleJwksUri,
                             @DefaultValue("false") boolean testTickets,
                             @DefaultValue("test.recipedealer.com") String testDomain,
                             @DefaultValue("15m") Duration ticketTtl,
                             @DefaultValue("15m") Duration emailCodeTtl,
                             @DefaultValue("5m") Duration nonceTtl,
                             @DefaultValue("15m") Duration ownerConfirmationTtl,
                             @DefaultValue("48h") Duration pairingCodeTtl,
                             @DefaultValue("24h") Duration transferTtl,
                             @DefaultValue("7d") Duration revertWindow,
                             @DefaultValue("5") int maxCodeFailures,
                             @DefaultValue("5") int mailsPerHour,
                             @DefaultValue("10") int mailsPerDay,
                             @DefaultValue("15") int wrongCodesPerDay,
                             @DefaultValue("10") int mailsPerAddressHour,
                             @DefaultValue("30") int mailsPerNetworkHour,
                             @DefaultValue("100") int alarmMailsPerHour,
                             @DefaultValue("200") int alarmWrongCodesPerHour,
                             String reviewEmail,
                             String reviewCode) {

    public AuthProperties {
        boolean email = reviewEmail != null && !reviewEmail.isBlank();
        boolean code = reviewCode != null && !reviewCode.isBlank();
        if (email != code) {
            throw new IllegalStateException("AUTH_REVIEW_EMAIL and AUTH_REVIEW_CODE must be set together");
        }
        if (code && !reviewCode.strip().matches("\\d{6}")) {
            throw new IllegalStateException("AUTH_REVIEW_CODE must be 6 digits");
        }
    }

    /** Whether the reviewer address and code are configured (the admin switch decides whether they work). */
    public boolean reviewConfigured() {
        return reviewEmail != null && !reviewEmail.isBlank();
    }

    public boolean googleEnabled() {
        return googleClientId != null && !googleClientId.isBlank();
    }

    /** Whether the address is in the test domain and the test path is on (stage). */
    public boolean testAddress(String emailKey) {
        return testTickets && emailKey.endsWith("@" + testDomain);
    }
}
