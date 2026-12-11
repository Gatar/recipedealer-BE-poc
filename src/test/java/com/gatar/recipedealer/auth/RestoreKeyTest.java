package com.gatar.recipedealer.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;

/**
 * Restore keys (Restore Credentials, accounts plan §6): registration with an attestation object or a bare public key,
 * the exchange for a new device of the same person, single use, and refusals (wrong signature, disconnected device,
 * the owner for someone else's key).
 */
@IntegrationTest
class RestoreKeyTest {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    @Autowired
    MockMvcTester mvc;

    @Autowired
    LoginRateLimiter rateLimiter;

    String ownerToken;
    String ownerPerson;
    String memberSession;
    String memberToken;

    @BeforeEach
    void setUp() {
        rateLimiter.reset();
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        String founded = TestAuth.found(mvc, TestAuth.testEmail("restore-" + sfx), "Bartek");
        ownerToken = TestAuth.read(founded, "$.token");
        ownerPerson = TestAuth.read(founded, "$.me.personId");
        memberSession = TestAuth.pair(mvc, TestAuth.pairingCode(mvc, ownerToken), "Kasia", "Stary");
        memberToken = TestAuth.read(memberSession, "$.token");
    }

    @Test
    void aRestoreKeyMovesThePersonToANewPhoneOnce() throws Exception {
        KeyPair key = keyPair();
        byte[] credentialId = randomId();
        assertThat(TestAuth.<Boolean>read(me(memberToken), "$.restoreKey")).isFalse();
        assertThat(register(memberToken, key, credentialId, true)).hasStatus(204);
        assertThat(TestAuth.<Boolean>read(me(memberToken), "$.restoreKey")).isTrue();

        var begun = restore(assertion(key, credentialId));
        assertThat(begun).hasStatusOk();
        String preview = TestAuth.body(begun);
        assertThat(TestAuth.<String>read(preview, "$.personId")).isEqualTo(TestAuth.read(memberSession, "$.me.personId"));
        assertThat(TestAuth.<String>read(preview, "$.deviceName")).isEqualTo("Stary");
        assertThat(TestAuth.<String>read(preview, "$.household.householdId"))
                .isEqualTo(TestAuth.read(memberSession, "$.me.household.householdId"));
        String ticket = TestAuth.read(preview, "$.restoreTicket");

        // the owner is not the old device's person: not selectable
        assertThat(rotate("{\"restoreTicket\": \"%s\", \"personId\": \"%s\"}".formatted(ticket, ownerPerson)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("owner_identity_required");
        // that refusal rolled back: the ticket still works
        var rotated = rotate("{\"restoreTicket\": \"%s\", \"deviceModel\": \"Pixel 10\"}".formatted(ticket));
        assertThat(rotated).hasStatus(201);
        String session = TestAuth.body(rotated);
        assertThat(TestAuth.<String>read(session, "$.me.personId")).isEqualTo(TestAuth.read(memberSession, "$.me.personId"));
        assertThat(TestAuth.<String>read(session, "$.me.deviceName")).isEqualTo("Stary");
        assertThat(TestAuth.<String>read(session, "$.me.deviceModel")).isEqualTo("Pixel 10");
        assertThat(TestAuth.<Boolean>read(session, "$.me.restoreKey")).isFalse();

        // the old phone keeps working, its key is used up (it registers a new one); the key opens nothing again
        assertThat(TestAuth.<Boolean>read(me(memberToken), "$.restoreKey")).isFalse();
        assertThat(rotate("{\"restoreTicket\": \"%s\"}".formatted(ticket)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_restore_key");
        assertThat(restore(assertion(key, credentialId)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_restore_key");
    }

    @Test
    void aBarePublicKeyRegistersAndOnlyItsSignatureOpens() throws Exception {
        KeyPair key = keyPair();
        byte[] credentialId = randomId();
        assertThat(register(ownerToken, key, credentialId, false)).hasStatus(204);
        assertThat(restore(assertion(keyPair(), credentialId)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_restore_key");
        var begun = restore(assertion(key, credentialId));
        assertThat(begun).hasStatusOk();
        // the owner's own key may continue as the owner
        assertThat(rotate("{\"restoreTicket\": \"%s\", \"personId\": \"%s\"}"
                .formatted(TestAuth.<String>read(TestAuth.body(begun), "$.restoreTicket"), ownerPerson))).hasStatus(201);
    }

    @Test
    void aDisconnectedDevicesKeyOpensNothing() throws Exception {
        KeyPair key = keyPair();
        byte[] credentialId = randomId();
        assertThat(register(memberToken, key, credentialId, true)).hasStatus(204);
        assertThat(TestAuth.send(mvc, HttpMethod.DELETE, "/v1/me/device", memberToken, null)).hasStatus(204);
        assertThat(restore(assertion(key, credentialId)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_restore_key");
    }

    @Test
    void aChallengeOfAnotherDeviceDoesNotRegister() throws Exception {
        String challenge = challenge(TestAuth.body(TestAuth.send(mvc, HttpMethod.POST, "/v1/me/restore-key/options",
                ownerToken, null)));
        KeyPair key = keyPair();
        String clientData = clientData("webauthn.create", challenge);
        String credential = """
                {"id": "%1$s", "rawId": "%1$s", "type": "public-key",
                 "response": {"clientDataJSON": "%2$s", "publicKey": "%3$s"}}"""
                .formatted(B64.encodeToString(randomId()), B64.encodeToString(clientData.getBytes(StandardCharsets.UTF_8)),
                        B64.encodeToString(key.getPublic().getEncoded()));
        assertThat(TestAuth.send(mvc, HttpMethod.PUT, "/v1/me/restore-key", memberToken, wrap(credential)))
                .hasStatus(400).bodyJson().extractingPath("$.error").isEqualTo("invalid_restore_key");
    }

    private MvcTestResult register(String token, KeyPair key, byte[] credentialId, boolean attestation) throws Exception {
        var options = TestAuth.send(mvc, HttpMethod.POST, "/v1/me/restore-key/options", token, null);
        assertThat(options).hasStatusOk();
        String requestJson = TestAuth.read(TestAuth.body(options), "$.requestJson");
        assertThat(TestAuth.<String>read(requestJson, "$.rp.id")).isEqualTo(RestoreKeys.RP_ID);
        String clientData = clientData("webauthn.create", TestAuth.read(requestJson, "$.challenge"));
        String response = attestation
                ? "\"attestationObject\": \"%s\"".formatted(B64.encodeToString(attestationObject(key, credentialId)))
                : "\"publicKey\": \"%s\"".formatted(B64.encodeToString(key.getPublic().getEncoded()));
        String credential = """
                {"id": "%1$s", "rawId": "%1$s", "type": "public-key",
                 "response": {"clientDataJSON": "%2$s", %3$s, "transports": ["internal"]}}"""
                .formatted(B64.encodeToString(credentialId), B64.encodeToString(clientData.getBytes(StandardCharsets.UTF_8)),
                        response);
        return TestAuth.send(mvc, HttpMethod.PUT, "/v1/me/restore-key", token, wrap(credential));
    }

    private String assertion(KeyPair key, byte[] credentialId) throws Exception {
        var options = mvc.post().uri("/v1/auth/restore/options").exchange();
        assertThat(options).hasStatusOk();
        String requestJson = TestAuth.read(TestAuth.body(options), "$.requestJson");
        byte[] clientData = clientData("webauthn.get", TestAuth.read(requestJson, "$.challenge"))
                .getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        auth.writeBytes(WebAuthn.sha256(RestoreKeys.RP_ID));
        auth.write(0); // silent: no user presence
        auth.writeBytes(new byte[4]);
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(key.getPrivate());
        signature.update(auth.toByteArray());
        signature.update(WebAuthn.sha256(clientData));
        return """
                {"id": "%1$s", "rawId": "%1$s", "type": "public-key",
                 "response": {"clientDataJSON": "%2$s", "authenticatorData": "%3$s", "signature": "%4$s",
                              "userHandle": "%5$s"}}"""
                .formatted(B64.encodeToString(credentialId), B64.encodeToString(clientData),
                        B64.encodeToString(auth.toByteArray()), B64.encodeToString(signature.sign()),
                        B64.encodeToString("recipedealer.com".getBytes(StandardCharsets.UTF_8)));
    }

    private MvcTestResult restore(String assertion) {
        return mvc.post().uri("/v1/auth/restore").contentType(MediaType.APPLICATION_JSON).content(wrap(assertion))
                .exchange();
    }

    private MvcTestResult rotate(String json) {
        return mvc.post().uri("/v1/devices/rotate").contentType(MediaType.APPLICATION_JSON).content(json).exchange();
    }

    private String me(String token) {
        return TestAuth.body(TestAuth.send(mvc, HttpMethod.GET, "/v1/me", token, null));
    }

    private static String challenge(String optionsBody) {
        return TestAuth.read(TestAuth.<String>read(optionsBody, "$.requestJson"), "$.challenge");
    }

    private static String clientData(String type, String challenge) {
        return "{\"type\":\"%s\",\"challenge\":\"%s\",\"origin\":\"android:apk-key-hash:test\",\"androidPackageName\":\"com.gatar.recipedealer\"}"
                .formatted(type, challenge);
    }

    /** The credential JSON as a JSON string value inside {"credential": …}. */
    private static String wrap(String credentialJson) {
        return "{\"credential\": \"%s\"}".formatted(credentialJson.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " "));
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static byte[] randomId() {
        byte[] id = new byte[16];
        new java.security.SecureRandom().nextBytes(id);
        return id;
    }

    /** CBOR {"fmt": "none", "attStmt": {}, "authData": …} with the key as COSE EC2. */
    private static byte[] attestationObject(KeyPair key, byte[] credentialId) {
        ECPublicKey ec = (ECPublicKey) key.getPublic();
        ByteArrayOutputStream cose = new ByteArrayOutputStream();
        cose.writeBytes(new byte[]{(byte) 0xa5, 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21, 0x58, 0x20});
        cose.writeBytes(fixed(ec.getW().getAffineX()));
        cose.writeBytes(new byte[]{0x22, 0x58, 0x20});
        cose.writeBytes(fixed(ec.getW().getAffineY()));
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        auth.writeBytes(WebAuthn.sha256(RestoreKeys.RP_ID));
        auth.write(0x41);
        auth.writeBytes(new byte[4]);
        auth.writeBytes(new byte[16]);
        auth.write(0);
        auth.write(credentialId.length);
        auth.writeBytes(credentialId);
        auth.writeBytes(cose.toByteArray());
        byte[] authData = auth.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xa3);
        text(out, "fmt");
        text(out, "none");
        text(out, "attStmt");
        out.write(0xa0);
        text(out, "authData");
        out.write(0x59);
        out.write(authData.length >> 8);
        out.write(authData.length & 0xff);
        out.writeBytes(authData);
        return out.toByteArray();
    }

    private static void text(ByteArrayOutputStream out, String s) {
        out.write(0x60 + s.length());
        out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] fixed(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[32];
        int copy = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - copy, out, 32 - copy, copy);
        return out;
    }
}
