package com.gatar.recipedealer.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.gatar.recipedealer.plan.FreeAiTrace;

/**
 * Hourly clean-up of short-lived login data: tickets, Google nonces, e-mail codes, retired logins past their undo
 * window, pairing codes and handovers long expired, identity changes past their window, and the free AI trace after
 * 24 months (docs/accounts-simplification.md §1, §8).
 */
@Component
public class AuthJanitor {

    private static final Logger log = LoggerFactory.getLogger(AuthJanitor.class);

    private final JdbcClient jdbc;
    private final Tickets tickets;
    private final GoogleSignIn google;
    private final EmailCodes codes;
    private final LoginIdentities identities;
    private final FreeAiTrace trace;
    private final RestoreKeys restoreKeys;

    public AuthJanitor(JdbcClient jdbc, Tickets tickets, GoogleSignIn google, EmailCodes codes,
                       LoginIdentities identities, FreeAiTrace trace, RestoreKeys restoreKeys) {
        this.restoreKeys = restoreKeys;
        this.jdbc = jdbc;
        this.tickets = tickets;
        this.google = google;
        this.codes = codes;
        this.identities = identities;
        this.trace = trace;
    }

    @Scheduled(fixedDelayString = "${recipedealer.auth.janitor-interval:1h}", initialDelayString = "2m")
    public void sweep() {
        int deleted = tickets.deleteExpired() + google.deleteExpired() + codes.deleteExpired()
                + identities.deleteExpired() + trace.deleteExpired() + restoreKeys.cleanUp()
                + jdbc.sql("""
                        DELETE FROM pairing_code
                        WHERE (used_at IS NOT NULL OR revoked_at IS NOT NULL OR expires_at < now())
                          AND coalesce(used_at, revoked_at, expires_at) < now() - interval '30 days'""").update()
                + jdbc.sql("""
                        DELETE FROM owner_transfer
                        WHERE coalesce(accepted_at, cancelled_at, expires_at) < now() - interval '30 days'
                          AND (accepted_at IS NOT NULL OR cancelled_at IS NOT NULL OR expires_at < now())""").update()
                + jdbc.sql("DELETE FROM identity_change WHERE revert_until < now() - interval '30 days'").update()
                + jdbc.sql("DELETE FROM household_deletion_link WHERE expires_at < now() - interval '1 day'").update();
        if (deleted > 0) {
            log.info("auth janitor removed {} expired rows", deleted);
        }
    }
}
