package com.gatar.recipedealer.auth;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.household.DeviceSlots;

/**
 * Tickets (§4, §10): proof of a login just verified (Google or e-mail code), single-use, valid 15 minutes. The app
 * spends one on one thing: a session of a new device, the owner's confirmation, a new login of the owner, accepting a
 * handover or claiming a migrated household. Only the hash is stored.
 */
@Component
public class Tickets {

    private static final String PREFIX = "rt_";

    private final JdbcClient jdbc;
    private final AuthProperties properties;
    private final LoginIdentities identities;
    private final DeviceSlots slots;
    private final SecureRandom random = new SecureRandom();

    public Tickets(JdbcClient jdbc, AuthProperties properties, LoginIdentities identities, DeviceSlots slots) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.identities = identities;
        this.slots = slots;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PersonRef(UUID personId, String name) {
    }

    /** The household a ticket opens, for "Kim jesteś?" and the device limit. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HouseholdRef(UUID householdId, String name, UUID ownerPersonId, List<PersonRef> persons,
                               DeviceSlots.State devices) {
    }

    /**
     * {@code household}: the household this login opens (null: none); {@code addressTaken}: none opens, but the address
     * belongs to a household, so no new one can be founded with it (409 {@code email_has_household}).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TicketView(String ticket, String email, Instant expiresAt, HouseholdRef household,
                             boolean addressTaken, DeletedRef deletedHousehold) {
    }

    /**
     * The login opens a deleted household that its owner can still restore (stage 8): {@code household} is null then,
     * and logging in or founding a new household is 409 {@code household_deleted} until it is restored or purged.
     * {@code recipes}: its own recipes (samples left out).
     */
    public record DeletedRef(String name, Instant restorableUntil, int recipes) {
    }

    @Transactional
    public TicketView issue(VerifiedIdentity identity) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiresAt = jdbc.sql("""
                        INSERT INTO login_ticket (id, ticket_hash, kind, google_sub, email, email_key, hosted_domain,
                                                  expires_at)
                        VALUES (:id, :hash, :kind, :sub, :email, :key, :hd, now() + make_interval(secs => :ttl))
                        RETURNING expires_at""")
                .param("id", Ids.newId()).param("hash", Hashing.sha256(ticket)).param("kind", identity.kind())
                .param("sub", identity.googleSub()).param("email", identity.email()).param("key", identity.emailKey())
                .param("hd", identity.hostedDomain()).param("ttl", (double) properties.ticketTtl().toSeconds())
                .query((rs, n) -> Jdbc.instant(rs, "expires_at")).single();
        identities.releaseDeleted();
        var match = identities.match(identity);
        DeletedRef deleted = match.householdId() == null ? null : deleted(match.householdId());
        return new TicketView(ticket, identity.email(), expiresAt,
                match.householdId() == null || deleted != null ? null : household(match.householdId()),
                match.addressTaken(), deleted);
    }

    private DeletedRef deleted(UUID householdId) {
        return jdbc.sql("""
                        SELECT h.name, h.purge_after,
                               (SELECT count(*) FROM recipe r WHERE r.household_id = h.id AND r.deleted_at IS NULL
                                  AND r.merged_into IS NULL AND r.sample_pack IS NULL) AS recipes
                        FROM household h WHERE h.id = :id AND h.deleted_at IS NOT NULL AND h.purge_after > now()""")
                .param("id", householdId)
                .query((rs, n) -> new DeletedRef(rs.getString("name"), Jdbc.instant(rs, "purge_after"),
                        rs.getInt("recipes")))
                .optional().orElse(null);
    }

    /** Spends a ticket; 403 {@code invalid_ticket} for a wrong, used or expired one. */
    @Transactional(propagation = Propagation.MANDATORY)
    public VerifiedIdentity consume(String ticket) {
        var identity = jdbc.sql("""
                        UPDATE login_ticket SET used_at = now()
                        WHERE ticket_hash = :hash AND used_at IS NULL AND expires_at > now()
                        RETURNING kind, google_sub, email, email_key, hosted_domain""")
                .param("hash", Hashing.sha256(ticket == null ? "" : ticket.strip()))
                .query((rs, n) -> new VerifiedIdentity(rs.getString("kind"), rs.getString("google_sub"),
                        rs.getString("email"), rs.getString("email_key"), rs.getString("hosted_domain")))
                .optional();
        return identity.orElseThrow(LoginIdentities::invalidTicket);
    }

    public HouseholdRef household(UUID householdId) {
        record Row(String name, UUID owner) {
        }
        Row row = jdbc.sql("SELECT name, owner_person_id FROM household WHERE id = :id")
                .param("id", householdId)
                .query((rs, n) -> new Row(rs.getString("name"), Jdbc.uuid(rs, "owner_person_id"))).single();
        List<PersonRef> persons = jdbc.sql("""
                        SELECT id, name FROM person WHERE household_id = :id AND deleted_at IS NULL
                        ORDER BY created_at, id""")
                .param("id", householdId)
                .query((rs, n) -> new PersonRef(Jdbc.uuid(rs, "id"), rs.getString("name"))).list();
        return new HouseholdRef(householdId, row.name(), row.owner(), persons, slots.state(householdId));
    }

    /** Deletes expired tickets. */
    @Transactional
    public int deleteExpired() {
        return jdbc.sql("DELETE FROM login_ticket WHERE expires_at < now() - interval '1 day'").update();
    }
}
