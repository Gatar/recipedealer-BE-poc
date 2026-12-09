package com.gatar.recipedealer.auth;

import java.util.List;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Google ID tokens checked with Google's published keys (JWKS, cached by Nimbus): RS256 signature, {@code iss}
 * {@code accounts.google.com}, {@code aud} = our web client id, {@code exp}.
 */
public class NimbusGoogleTokenVerifier implements GoogleTokenVerifier {

    private static final List<String> ISSUERS = List.of("https://accounts.google.com", "accounts.google.com");

    private final NimbusJwtDecoder decoder;

    public NimbusGoogleTokenVerifier(String jwksUri, String clientId) {
        decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri).build();
        OAuth2TokenValidator<Jwt> issuer = jwt -> ISSUERS.contains(jwt.getClaimAsString("iss"))
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "wrong issuer", null));
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience() != null && jwt.getAudience().contains(clientId)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "wrong audience", null));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(), issuer, audience));
    }

    @Override
    public Claims verify(String idToken) {
        try {
            Jwt jwt = decoder.decode(idToken);
            Object verified = jwt.getClaim("email_verified");
            return new Claims(jwt.getSubject(), jwt.getClaimAsString("email"),
                    Boolean.TRUE.equals(verified) || "true".equals(verified), jwt.getClaimAsString("hd"),
                    jwt.getClaimAsString("nonce"));
        } catch (JwtException e) {
            throw new InvalidTokenException(e.getMessage(), e);
        }
    }
}
