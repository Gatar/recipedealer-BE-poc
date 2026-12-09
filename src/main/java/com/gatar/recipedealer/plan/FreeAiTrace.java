package com.gatar.recipedealer.plan;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.auth.ServerSecret;
import com.gatar.recipedealer.auth.VerifiedIdentity;

/**
 * The free AI trace (§1): free AI recipes used per login (Google account, normalized address), so that deleting and
 * founding a household again, or a Gmail alias, gives no new free AI recipes. Only an HMAC of the login is stored
 * (addresses can be guessed), deleted 24 months after its last use. A new household starts with the most any of its
 * owner's logins used ({@code household.free_ai_carried}), counted against the free plan's total.
 */
@Component
public class FreeAiTrace {

    private final JdbcClient jdbc;
    private final ServerSecret secret;
    private final LoginIdentities identities;

    public FreeAiTrace(JdbcClient jdbc, ServerSecret secret, LoginIdentities identities) {
        this.jdbc = jdbc;
        this.secret = secret;
        this.identities = identities;
    }

    /** Free AI recipes the login used before (0 if never). */
    public int used(VerifiedIdentity identity) {
        return hashes(identity.googleSub(), identity.emailKey()).stream()
                .mapToInt(hash -> jdbc.sql("SELECT used FROM free_ai_trace WHERE identity_hash = :hash")
                        .param("hash", hash).query(Integer.class).optional().orElse(0))
                .max().orElse(0);
    }

    /** One more free AI recipe of the household: counted for each live login of its owner (none: nothing). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID householdId) {
        for (var login : identities.live(householdId)) {
            for (byte[] hash : hashes(login.googleSub(), login.emailKey())) {
                jdbc.sql("""
                                INSERT INTO free_ai_trace (identity_hash, used, last_used_at) VALUES (:hash, 1, now())
                                ON CONFLICT (identity_hash) DO UPDATE
                                    SET used = free_ai_trace.used + 1, last_used_at = now()""")
                        .param("hash", hash).update();
            }
        }
    }

    /** Deletes traces unused for 24 months. */
    @Transactional
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM free_ai_trace WHERE last_used_at < now() - interval '24 months'").update();
    }

    private List<byte[]> hashes(String googleSub, String emailKey) {
        return googleSub == null ? List.of(secret.hmac("free_ai", "email", emailKey))
                : List.of(secret.hmac("free_ai", "google", googleSub), secret.hmac("free_ai", "email", emailKey));
    }
}
