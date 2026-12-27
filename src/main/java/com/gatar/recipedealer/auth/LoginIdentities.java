package com.gatar.recipedealer.auth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

/**
 * The owner's logins ({@code login_identity}, §1): one primary (Google or e-mail) and optionally one backup e-mail
 * address. Which household a verified login opens:
 * <ul>
 * <li>Google: the household whose Google login has this {@code sub}; otherwise, only for a Gmail or Workspace
 * address, the household whose login (primary or backup) has this address;</li>
 * <li>e-mail code: the household whose e-mail login has this address; otherwise the household whose Google login has
 * it, only for a Gmail or Workspace address.</li>
 * </ul>
 * An address (and a Google account) belongs to at most one household, also while it is retired (it may come back by
 * the "Not me" link); the same owner may use one address for Google and for the backup.
 */
@Component
public class LoginIdentities {

    public static final String PRIMARY = "primary";
    public static final String BACKUP = "backup";

    private final JdbcClient jdbc;

    public LoginIdentities(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * {@code householdId}: the household this login opens (null: none); {@code addressTaken}: no household opens, but
     * the address or Google account belongs to one, so it cannot found a new household either.
     */
    public record Match(UUID householdId, boolean addressTaken) {

        public boolean none() {
            return householdId == null && !addressTaken;
        }
    }

    /** A login of the owner, shown to every member (full addresses, §10). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LoginView(UUID loginId, String kind, String role, String email, Instant verifiedAt) {
    }

    /** Row of a live (not retired) login. */
    public record Row(UUID id, UUID householdId, UUID personId, String kind, String role, String googleSub,
                      String email, String emailKey, String hostedDomain) {

        /** Whether an e-mail code to this login's address logs in (§1). */
        public boolean codeLogs() {
            return VerifiedIdentity.EMAIL.equals(kind) || EmailAddresses.trustedGoogleAddress(emailKey, hostedDomain);
        }
    }

    /** Serializes every change of logins, so the uniqueness of addresses across households holds. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('login_identity'))").query().singleRow();
    }

    public Match match(VerifiedIdentity identity) {
        Optional<UUID> household = Optional.empty();
        if (identity.google()) {
            household = household("google_sub = :sub", identity);
            if (household.isEmpty() && EmailAddresses.trustedGoogleAddress(identity.emailKey(), identity.hostedDomain())) {
                household = household("email_key = :key", identity);
            }
        } else {
            household = household("email_key = :key AND kind = 'email'", identity);
            if (household.isEmpty()) {
                household = household("""
                        email_key = :key AND kind = 'google'
                        AND (email_key LIKE '%@gmail.com' OR coalesce(hosted_domain, '') <> '')""", identity);
            }
        }
        if (household.isPresent()) {
            return new Match(household.get(), false);
        }
        return new Match(null, taken(identity, null));
    }

    /**
     * 409 {@code email_has_household} when the address or Google account of the login belongs to a household other
     * than {@code householdId} (null: any household). The caller holds {@link #lock}.
     */
    public void requireFree(VerifiedIdentity identity, UUID householdId) {
        if (taken(identity, householdId)) {
            throw ApiException.conflict("email_has_household", "this address already has a household; log in with "
                    + (identity.google() ? "a code sent to it" : "it"));
        }
    }

    private boolean taken(VerifiedIdentity identity, UUID householdId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM login_identity
                                       WHERE (email_key = :key OR (CAST(:sub AS text) IS NOT NULL AND google_sub = :sub))
                                         AND (CAST(:household AS uuid) IS NULL OR household_id <> :household))""")
                .param("key", identity.emailKey()).param("sub", identity.googleSub()).param("household", householdId)
                .query(Boolean.class).single();
    }

    private Optional<UUID> household(String condition, VerifiedIdentity identity) {
        return jdbc.sql("SELECT household_id FROM login_identity WHERE retired_at IS NULL AND " + condition + " LIMIT 1")
                .param("sub", identity.googleSub()).param("key", identity.emailKey())
                .query(UUID.class).optional();
    }

    /**
     * A new live login of the household's owner; the caller holds {@link #lock} and checked {@link #requireFree}. A
     * Google account the household replaced within the revert window still has its row ({@code google_sub} is unique,
     * retired rows included): that row comes back with its id, which older "Not me" links refer to.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID add(UUID householdId, UUID personId, String role, VerifiedIdentity identity) {
        if (identity.google()) {
            Optional<UUID> back = jdbc.sql("""
                            UPDATE login_identity
                            SET retired_at = NULL, retired_until = NULL, person_id = :person, role = :role,
                                email = :email, email_key = :key, hosted_domain = :hd, verified_at = now()
                            WHERE household_id = :household AND google_sub = :sub RETURNING id""")
                    .param("person", personId).param("role", role).param("email", identity.email())
                    .param("key", identity.emailKey()).param("hd", identity.hostedDomain())
                    .param("household", householdId).param("sub", identity.googleSub())
                    .query(UUID.class).optional();
            if (back.isPresent()) {
                return back.get();
            }
        }
        UUID id = Ids.newId();
        jdbc.sql("""
                        INSERT INTO login_identity (id, household_id, person_id, kind, role, google_sub, email, email_key,
                                                    hosted_domain, verified_at)
                        VALUES (:id, :household, :person, :kind, :role, :sub, :email, :key, :hd, now())""")
                .param("id", id).param("household", householdId).param("person", personId)
                .param("kind", identity.kind()).param("role", role).param("sub", identity.googleSub())
                .param("email", identity.email()).param("key", identity.emailKey())
                .param("hd", identity.hostedDomain()).update();
        return id;
    }

    /**
     * Frees the logins of households deleted for good that the purge has not removed yet (it runs every few minutes),
     * so their owner can found a new household at once instead of being shown the old one.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseDeleted() {
        jdbc.sql("""
                        DELETE FROM login_identity WHERE household_id IN (
                            SELECT id FROM household
                            WHERE deleted_at IS NOT NULL AND coalesce(purge_after, deleted_at) <= now())""").update();
    }

    /** Takes a login out of use; it keeps its address until {@code until} (the revert window), then it is deleted. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void retire(UUID identityId, Instant until) {
        jdbc.sql("UPDATE login_identity SET retired_at = now(), retired_until = :until WHERE id = :id AND retired_at IS NULL")
                .param("until", Jdbc.timestamp(until)).param("id", identityId).update();
    }

    /** The household's live logins, primary first. */
    public List<Row> live(UUID householdId) {
        return jdbc.sql("""
                        SELECT * FROM login_identity WHERE household_id = :household AND retired_at IS NULL
                        ORDER BY role = 'backup', created_at""")
                .param("household", householdId)
                .query((rs, n) -> new Row(Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "household_id"),
                        Jdbc.uuid(rs, "person_id"), rs.getString("kind"), rs.getString("role"),
                        rs.getString("google_sub"), rs.getString("email"), rs.getString("email_key"),
                        rs.getString("hosted_domain")))
                .list();
    }

    public List<LoginView> views(UUID householdId) {
        return jdbc.sql("""
                        SELECT id, kind, role, email, verified_at FROM login_identity
                        WHERE household_id = :household AND retired_at IS NULL ORDER BY role = 'backup', created_at""")
                .param("household", householdId)
                .query((rs, n) -> new LoginView(Jdbc.uuid(rs, "id"), rs.getString("kind"), rs.getString("role"),
                        rs.getString("email"), Jdbc.instant(rs, "verified_at")))
                .list();
    }

    /**
     * Whether the verified login is a live login of this household (the owner proving itself, §7); for an e-mail
     * code only where a code logs in (§1).
     */
    public boolean belongsTo(VerifiedIdentity identity, UUID householdId) {
        return householdId.equals(match(identity).householdId());
    }

    /** Deletes retired logins whose revert window is over. */
    @Transactional
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM login_identity WHERE retired_at IS NOT NULL AND retired_until < now()").update();
    }

    static ApiException invalidTicket() {
        return new ApiException(HttpStatus.FORBIDDEN, "invalid_ticket", "the ticket is wrong, used or expired");
    }
}
