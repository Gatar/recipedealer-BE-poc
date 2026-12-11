package com.gatar.recipedealer.auth;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.ApiException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Restore keys (Credential Manager "Restore Credentials", accounts plan §6, stage 7; chosen over Block Store on
 * 2026-12-11: Google Play requires sign-in restoration from April 2027 and counts Block Store only for integrations
 * live by 2026-09-30). The phone keeps an ES256 key pair the system copies to a new phone (device-to-device transfer,
 * or the end-to-end encrypted cloud backup); this server keeps the public half per device. On the new phone the app
 * signs a challenge with it ({@link #begin}): a valid signature gives a restore ticket for "Kim jesteś?", and
 * {@code POST /v1/devices/rotate} with that ticket uses the key up for a new device of the person.
 *
 * <p>Challenges are stateless: {@code kind.random.expiry.bound.hmac} (bound = the registering device, or "-"). The
 * client data's origin is not checked: the system binds the key to this app's package and signing key, so no other
 * app can sign with it; user presence is not required either (the get runs without UI).
 */
@Service
public class RestoreKeys {

    private static final Logger log = LoggerFactory.getLogger(RestoreKeys.class);

    /** Relying party of every environment (stage keys too): the app reads the environment from {@code user.id}. */
    public static final String RP_ID = "recipedealer.com";
    static final String RESTORE_KEY = "restore";
    private static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    private static final Duration TICKET_TTL = Duration.ofMinutes(15);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final ServerSecret secret;
    private final LoginRateLimiter rateLimiter;
    private final Tickets tickets;
    private final String environment;
    private final SecureRandom random = new SecureRandom();

    public RestoreKeys(JdbcClient jdbc, ServerSecret secret, LoginRateLimiter rateLimiter, Tickets tickets,
                       AuthProperties properties) {
        this.jdbc = jdbc;
        this.secret = secret;
        this.rateLimiter = rateLimiter;
        this.tickets = tickets;
        String host = URI.create(properties.publicUrl()).getHost();
        this.environment = host == null ? RP_ID : host;
    }

    /** {@code requestJson}: passed unchanged to Credential Manager. */
    public record Options(String requestJson) {
    }

    /**
     * What a restore key opens: {@code restoreTicket} for {@code POST /v1/devices/rotate}, the household for "Kim
     * jesteś?" with {@code personId} (the old device's person) preselected, and the old device's name.
     */
    public record RestorePreview(String restoreTicket, Instant expiresAt, Tickets.HouseholdRef household,
                                 UUID personId, String deviceName) {
    }

    /** Creation options for the calling device's key (WebAuthn PublicKeyCredentialCreationOptions JSON). */
    public Options createOptions(UUID deviceId) {
        Map<String, Object> options = Map.of(
                "challenge", WebAuthn.encode(challenge("create", deviceId.toString()).getBytes(StandardCharsets.UTF_8)),
                "rp", Map.of("id", RP_ID, "name", "RecipeDealer"),
                "user", Map.of("id", WebAuthn.encode(environment.getBytes(StandardCharsets.UTF_8)),
                        "name", "RecipeDealer", "displayName", "RecipeDealer"),
                "pubKeyCredParams", List.of(Map.of("type", "public-key", "alg", -7)),
                "timeout", 60000,
                "attestation", "none",
                "excludeCredentials", List.of(),
                "authenticatorSelection", Map.of("residentKey", "required", "requireResidentKey", true,
                        "userVerification", "discouraged"));
        return new Options(JSON.writeValueAsString(options));
    }

    /** Request options to sign with a restore key on a new phone (WebAuthn PublicKeyCredentialRequestOptions JSON). */
    public Options requestOptions() {
        Map<String, Object> options = Map.of(
                "challenge", WebAuthn.encode(challenge("get", "-").getBytes(StandardCharsets.UTF_8)),
                "rpId", RP_ID,
                "allowCredentials", List.of(),
                "timeout", 60000,
                "userVerification", "discouraged");
        return new Options(JSON.writeValueAsString(options));
    }

    /**
     * Stores the calling device's key (the registration response JSON of Credential Manager), replacing the device's
     * previous one. 400 {@code invalid_restore_key} for anything that does not verify.
     */
    @Transactional
    public void register(UUID deviceId, String credentialJson) {
        byte[] credentialId;
        byte[] spki;
        try {
            JsonNode credential = JSON.readTree(credentialJson);
            JsonNode response = credential.path("response");
            byte[] clientData = WebAuthn.decode(text(response, "clientDataJSON"));
            checkClientData(clientData, "webauthn.create", "create", deviceId.toString());
            credentialId = WebAuthn.decode(text(credential, credential.hasNonNull("rawId") ? "rawId" : "id"));
            if (response.hasNonNull("attestationObject")) {
                WebAuthn.AuthData auth = WebAuthn.authData(
                        WebAuthn.attestationAuthData(WebAuthn.decode(text(response, "attestationObject"))));
                if (!ServerSecret.same(auth.rpIdHash(), WebAuthn.sha256(RP_ID)) || auth.publicKeySpki() == null
                        || !Arrays.equals(auth.credentialId(), credentialId)) {
                    throw new IllegalArgumentException("authenticator data does not match");
                }
                spki = auth.publicKeySpki();
            } else {
                spki = WebAuthn.decode(text(response, "publicKey"));
            }
            WebAuthn.p256(spki);
            if (credentialId.length == 0 || credentialId.length > 1023) {
                throw new IllegalArgumentException("credential id length");
            }
        } catch (RuntimeException e) {
            log.info("Restore key of device {} refused: {}", deviceId, e.getMessage());
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_restore_key",
                    "the restore key does not verify: " + e.getMessage());
        }
        jdbc.sql("DELETE FROM restore_key WHERE device_id = :device OR credential_id = :credential")
                .param("device", deviceId).param("credential", credentialId).update();
        jdbc.sql("INSERT INTO restore_key (credential_id, device_id, public_key) VALUES (:credential, :device, :key)")
                .param("credential", credentialId).param("device", deviceId).param("key", spki).update();
    }

    /**
     * Checks a signature of a restore key (the assertion JSON of Credential Manager) and returns a restore ticket; the
     * key is not used up yet. 403 {@code invalid_restore_key} (unknown, used, its device disconnected or its person
     * removed, bad signature; counted under {@value #RESTORE_KEY}); 409 {@code household_deleted}.
     */
    @Transactional
    public RestorePreview begin(String credentialJson) {
        rateLimiter.check(RESTORE_KEY);
        record Key(byte[] spki, UUID personId, UUID householdId, String deviceName, boolean householdDeleted) {
        }
        byte[] credentialId;
        Key key;
        try {
            JsonNode credential = JSON.readTree(credentialJson);
            JsonNode response = credential.path("response");
            credentialId = WebAuthn.decode(text(credential, credential.hasNonNull("rawId") ? "rawId" : "id"));
            byte[] clientData = WebAuthn.decode(text(response, "clientDataJSON"));
            byte[] authData = WebAuthn.decode(text(response, "authenticatorData"));
            byte[] signature = WebAuthn.decode(text(response, "signature"));
            checkClientData(clientData, "webauthn.get", "get", "-");
            if (!ServerSecret.same(WebAuthn.authData(authData).rpIdHash(), WebAuthn.sha256(RP_ID))) {
                throw new IllegalArgumentException("rpIdHash");
            }
            key = jdbc.sql("""
                            SELECT k.public_key, d.user_id, p.household_id, d.device_name, h.deleted_at IS NOT NULL AS gone
                            FROM restore_key k JOIN device_token d ON d.id = k.device_id
                            JOIN person p ON p.id = d.user_id JOIN household h ON h.id = p.household_id
                            WHERE k.credential_id = :credential AND d.revoked_at IS NULL AND p.deleted_at IS NULL""")
                    .param("credential", credentialId)
                    .query((rs, n) -> new Key(rs.getBytes("public_key"), Jdbc.uuid(rs, "user_id"),
                            Jdbc.uuid(rs, "household_id"), rs.getString("device_name"), rs.getBoolean("gone")))
                    .optional().orElseThrow(() -> new IllegalArgumentException("unknown restore key"));
            if (!WebAuthn.verify(key.spki(), authData, clientData, signature)) {
                throw new IllegalArgumentException("signature");
            }
        } catch (RuntimeException e) {
            if (e instanceof ApiException api) {
                throw api;
            }
            log.info("Restore refused: {}", e.getMessage());
            rateLimiter.failure(RESTORE_KEY);
            throw invalid();
        }
        if (key.householdDeleted()) {
            throw ApiException.conflict("household_deleted", "the household was deleted");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = "rt_" + WebAuthn.encode(bytes);
        Instant expires = Instant.now().plus(TICKET_TTL);
        jdbc.sql("""
                        INSERT INTO restore_ticket (ticket_hash, credential_id, expires_at)
                        VALUES (:hash, :credential, now() + :ttl * interval '1 second')""")
                .param("hash", Hashing.sha256(ticket)).param("credential", credentialId)
                .param("ttl", TICKET_TTL.toSeconds()).update();
        return new RestorePreview(ticket, expires, tickets.household(key.householdId()), key.personId(),
                key.deviceName());
    }

    /**
     * Uses a restore ticket and its key up; returns the old device. 403 {@code invalid_restore_key} when the ticket is
     * unknown, expired or used, or the key was used meanwhile.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID consume(String ticket) {
        byte[] credentialId = jdbc.sql("""
                        DELETE FROM restore_ticket WHERE ticket_hash = :hash AND expires_at > now()
                        RETURNING credential_id""")
                .param("hash", Hashing.sha256(ticket == null ? "" : ticket.strip()))
                .query((rs, n) -> rs.getBytes(1)).optional().orElseThrow(() -> {
                    rateLimiter.failure(RESTORE_KEY);
                    return invalid();
                });
        return jdbc.sql("DELETE FROM restore_key WHERE credential_id = :credential RETURNING device_id")
                .param("credential", credentialId).query((rs, n) -> Jdbc.uuid(rs, "device_id"))
                .optional().orElseThrow(RestoreKeys::invalid);
    }

    /** Expired tickets and keys of disconnected devices (hourly, {@link AuthJanitor}). */
    @Transactional
    public int cleanUp() {
        return jdbc.sql("DELETE FROM restore_ticket WHERE expires_at < now()").update()
                + jdbc.sql("""
                        DELETE FROM restore_key k USING device_token d
                        WHERE d.id = k.device_id AND d.revoked_at IS NOT NULL""").update();
    }

    public static ApiException invalid() {
        return new ApiException(HttpStatus.FORBIDDEN, "invalid_restore_key",
                "the restore key is unknown, was already used or its device was disconnected");
    }

    private String challenge(String kind, String bound) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String body = WebAuthn.encode(bytes) + "." + Instant.now().plus(CHALLENGE_TTL).getEpochSecond() + "." + bound;
        return body + "." + WebAuthn.encode(secret.hmac("restore_" + kind, body));
    }

    private void checkClientData(byte[] clientDataJson, String type, String kind, String bound) {
        JsonNode client = JSON.readTree(clientDataJson);
        if (!type.equals(client.path("type").asString(""))) {
            throw new IllegalArgumentException("client data type");
        }
        String challenge = new String(WebAuthn.decode(text(client, "challenge")), StandardCharsets.UTF_8);
        int last = challenge.lastIndexOf('.');
        String[] parts = challenge.split("\\.");
        if (last < 0 || parts.length != 4 || !bound.equals(parts[2])) {
            throw new IllegalArgumentException("challenge");
        }
        String body = challenge.substring(0, last);
        if (!ServerSecret.same(WebAuthn.decode(parts[3]), secret.hmac("restore_" + kind, body))) {
            throw new IllegalArgumentException("challenge signature");
        }
        if (Instant.ofEpochSecond(Long.parseLong(parts[1])).isBefore(Instant.now())) {
            throw new IllegalArgumentException("challenge expired");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("missing " + field);
        }
        return value.asString();
    }
}
