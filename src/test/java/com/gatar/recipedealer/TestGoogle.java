package com.gatar.recipedealer;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.gatar.recipedealer.auth.GoogleTokenVerifier;

/** Google ID tokens for tests: {@link #token} registers the claims a fake token stands for. */
public class TestGoogle implements GoogleTokenVerifier {

    private final Map<String, Claims> tokens = new ConcurrentHashMap<>();

    public String token(String sub, String email, boolean emailVerified, String hostedDomain, String nonce) {
        String token = "test-id-token-" + UUID.randomUUID();
        tokens.put(token, new Claims(sub, email, emailVerified, hostedDomain, nonce));
        return token;
    }

    @Override
    public Claims verify(String idToken) {
        Claims claims = tokens.get(idToken);
        if (claims == null) {
            throw new InvalidTokenException("unknown test token", null);
        }
        return claims;
    }
}
