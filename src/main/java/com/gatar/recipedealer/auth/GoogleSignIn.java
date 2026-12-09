package com.gatar.recipedealer.auth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * Sign in with Google (§4). The app first asks for a {@code nonce} and passes it to Credential Manager; Google puts it
 * into the ID token, and only a token with a nonce this server issued, not expired and not used before, is accepted:
 * an intercepted ID token (valid about an hour) cannot be replayed. The nonce is stateless until used (random +
 * expiry + HMAC); a successful sign-in records it until it expires.
 */
@Component
public class GoogleSignIn {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final JdbcClient jdbc;
    private final AuthProperties properties;
    private final ServerSecret secret;
    private final GoogleTokenVerifier verifier;
    private final Tickets tickets;
    private final SecureRandom random = new SecureRandom();

    public GoogleSignIn(JdbcClient jdbc, AuthProperties properties, ServerSecret secret, GoogleTokenVerifier verifier,
                        Tickets tickets) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.secret = secret;
        this.verifier = verifier;
        this.tickets = tickets;
    }

    public String nonce() {
        requireEnabled();
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String body = B64.encodeToString(bytes) + "." + Instant.now().plus(properties.nonceTtl()).getEpochSecond();
        return body + "." + B64.encodeToString(secret.hmac("google_nonce", body));
    }

    /** A ticket for the Google account of a valid ID token; 403 {@code invalid_google_token}. */
    @Transactional
    public Tickets.TicketView signIn(String idToken) {
        requireEnabled();
        GoogleTokenVerifier.Claims claims;
        try {
            claims = verifier.verify(idToken == null ? "" : idToken.strip());
        } catch (GoogleTokenVerifier.InvalidTokenException e) {
            throw invalid("the ID token does not verify");
        }
        if (claims.sub() == null || claims.email() == null || !claims.emailVerified()) {
            throw invalid("the Google account has no verified e-mail address");
        }
        Instant expires = nonceExpiry(claims.nonce());
        int recorded = jdbc.sql("""
                        INSERT INTO google_nonce_used (nonce_hash, expires_at) VALUES (:hash, :expires)
                        ON CONFLICT DO NOTHING""")
                .param("hash", Hashing.sha256(claims.nonce())).param("expires", Jdbc.timestamp(expires)).update();
        if (recorded == 0) {
            throw invalid("the nonce was used already");
        }
        String email = EmailAddresses.checked(claims.email());
        String hd = claims.hostedDomain() == null || claims.hostedDomain().isBlank() ? null : claims.hostedDomain();
        return tickets.issue(new VerifiedIdentity(VerifiedIdentity.GOOGLE, claims.sub(), email,
                EmailAddresses.key(email), hd));
    }

    /** The expiry of a nonce this server issued; 403 for a forged, malformed or expired one. */
    private Instant nonceExpiry(String nonce) {
        if (nonce == null) {
            throw invalid("the ID token has no nonce");
        }
        int last = nonce.lastIndexOf('.');
        int first = nonce.indexOf('.');
        if (first < 0 || last <= first) {
            throw invalid("malformed nonce");
        }
        String body = nonce.substring(0, last);
        byte[] mac = secret.hmac("google_nonce", body);
        if (!ServerSecret.same(B64.encodeToString(mac).getBytes(StandardCharsets.US_ASCII),
                nonce.substring(last + 1).getBytes(StandardCharsets.US_ASCII))) {
            throw invalid("the nonce was not issued by this server");
        }
        Instant expires;
        try {
            expires = Instant.ofEpochSecond(Long.parseLong(body.substring(first + 1)));
        } catch (NumberFormatException e) {
            throw invalid("malformed nonce");
        }
        if (expires.isBefore(Instant.now())) {
            throw invalid("the nonce expired");
        }
        return expires;
    }

    /** Deletes used nonces that expired. */
    @Transactional
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM google_nonce_used WHERE expires_at < now()").update();
    }

    private void requireEnabled() {
        if (!properties.googleEnabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "google_disabled", "Google sign-in is not configured");
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "invalid_google_token", message);
    }
}
