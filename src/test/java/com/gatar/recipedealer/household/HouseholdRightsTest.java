package com.gatar.recipedealer.household;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestGoogle;
import com.gatar.recipedealer.TestMail;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.auth.LoginRateLimiter;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.plan.FreeAiTrace;
import com.gatar.recipedealer.purge.PurgeService;

/**
 * Rights in a household (docs/accounts-simplification.md §2, §5–§7, §11): the owner and its logins, the owner's
 * confirmation per device, pairing codes, the device limit, restore secrets, identity changes with the "To nie ja"
 * link, the two-step handover and claiming a migrated household. Ids of another household answer 404 (see
 * {@link HouseholdIsolationTest}).
 */
@IntegrationTest
class HouseholdRightsTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TestMail mail;

    @Autowired
    TestGoogle google;

    @Autowired
    LoginRateLimiter rateLimiter;

    @Autowired
    DeviceTokenService tokens;

    @Autowired
    FreeAiTrace trace;

    @Autowired
    LoginIdentities identities;

    @Autowired
    PurgeService purge;

    @Autowired
    TransactionTemplate tx;

    String sfx;
    String ownerEmail;
    String ownerToken;
    String ownerPerson;
    String household;
    String memberToken;
    String memberPerson;

    @BeforeEach
    void setUp() {
        rateLimiter.reset();
        sfx = UUID.randomUUID().toString().substring(0, 8);
        ownerEmail = TestAuth.testEmail("owner-" + sfx);
        String founded = TestAuth.found(mvc, ownerEmail, "Bartek");
        ownerToken = TestAuth.read(founded, "$.token");
        ownerPerson = TestAuth.read(founded, "$.me.personId");
        household = TestAuth.read(founded, "$.me.household.householdId");
        String member = TestAuth.pair(mvc, TestAuth.pairingCode(mvc, ownerToken), "Ania", "Galaxy");
        memberToken = TestAuth.read(member, "$.token");
        memberPerson = TestAuth.read(member, "$.me.personId");
    }

    private MvcTestResult send(HttpMethod method, String uri, String token, String json) {
        return TestAuth.send(mvc, method, uri, token, json);
    }

    private String me(String token) {
        return TestAuth.body(send(HttpMethod.GET, "/v1/me", token, null));
    }

    /** A ticket by a mailed code for a real-looking address (so identity mails are recorded). */
    private String codeTicket(String email) {
        int before = mail.to(email).size();
        assertThat(mvc.post().uri("/v1/auth/email/start").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"%s\"}".formatted(email))).hasStatus(202);
        String code = mail.code(email, before + 1);
        var verified = mvc.post().uri("/v1/auth/email/verify").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"%s\", \"code\": \"%s\"}".formatted(email, code)).exchange();
        assertThat(verified).hasStatusOk();
        return TestAuth.read(TestAuth.body(verified), "$.ticket");
    }

    private MvcTestResult confirm(String token, String ticket) {
        return send(HttpMethod.POST, "/v1/household/owner-confirmation", token, "{\"ticket\": \"%s\"}".formatted(ticket));
    }

    private void expire(String token) {
        jdbc.sql("UPDATE device_token SET owner_confirmed_until = now() - interval '1 minute' WHERE id = :id")
                .param("id", UUID.fromString(TestAuth.read(me(token), "$.deviceId"))).update();
    }

    @Test
    void theFounderIsTheOwnerWithItsLoginAndAConfirmedDevice() {
        String me = me(ownerToken);
        assertThat(TestAuth.<Boolean>read(me, "$.owner")).isTrue();
        assertThat(TestAuth.<String>read(me, "$.ownerConfirmedUntil")).isNotNull();
        assertThat(TestAuth.<Boolean>read(me, "$.restoreKey")).isFalse();
        assertThat(TestAuth.<String>read(me, "$.deviceModel")).isEqualTo("Pixel 9");
        assertThat(TestAuth.<String>read(me, "$.household.name")).isEqualTo("Dom");
        assertThat(TestAuth.<String>read(me, "$.household.ownerName")).isEqualTo("Bartek");
        assertThat(TestAuth.<List<String>>read(me, "$.household.ownerLogins[*].email")).containsExactly(ownerEmail);
        assertThat(TestAuth.<Integer>read(me, "$.household.usage.devices")).isEqualTo(2);
        assertThat(TestAuth.<Boolean>read(me(memberToken), "$.owner")).isFalse();
        assertThat(TestAuth.<Object>read(me(memberToken), "$.ownerConfirmedUntil")).isNull();

        // the owner's login on another phone: the ticket names the household, the owner's device is confirmed
        var again = mvc.post().uri("/v1/admin/test-tickets")
                .header("Authorization", TestAuth.adminBasic()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"" + ownerEmail + "\"}").exchange();
        assertThat(TestAuth.<String>read(TestAuth.body(again), "$.household.householdId")).isEqualTo(household);
        assertThat(TestAuth.<String>read(TestAuth.body(again), "$.household.ownerPersonId")).isEqualTo(ownerPerson);
        var second = TestAuth.session(mvc, """
                {"ticket": "%s", "personId": "%s", "deviceName": "Tablet"}"""
                .formatted(TestAuth.<String>read(TestAuth.body(again), "$.ticket"), ownerPerson));
        assertThat(second).hasStatus(201);
        assertThat(TestAuth.<String>read(TestAuth.body(second), "$.me.ownerConfirmedUntil")).isNotNull();
        // a ticket is used once
        assertThat(TestAuth.session(mvc, """
                {"ticket": "%s", "personId": "%s", "deviceName": "Tablet"}"""
                .formatted(TestAuth.<String>read(TestAuth.body(again), "$.ticket"), ownerPerson))).hasStatus(403);
    }

    @Test
    void pairingCodesShowTheHouseholdAndNeverMakeAnOwner() {
        var code = TestAuth.body(send(HttpMethod.POST, "/v1/household/pairing-codes", memberToken, null));
        String shown = TestAuth.read(code, "$.code");
        assertThat(shown).matches("[A-Z2-9]{5}-[A-Z2-9]{5}");
        assertThat(TestAuth.<String>read(code, "$.url")).endsWith("/j#" + shown.replace("-", ""));

        var preview = mvc.post().uri("/v1/auth/pair/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\": \"" + shown.toLowerCase() + "\"}").exchange();
        assertThat(preview).hasStatusOk();
        assertThat(TestAuth.<String>read(TestAuth.body(preview), "$.household.ownerPersonId")).isEqualTo(ownerPerson);
        assertThat(TestAuth.<List<String>>read(TestAuth.body(preview), "$.household.persons[*].name"))
                .containsExactly("Bartek", "Ania");

        assertThat(TestAuth.pairRequest(mvc, """
                {"code": "%s", "personId": "%s", "deviceName": "Obcy"}""".formatted(shown, ownerPerson)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("owner_identity_required");
        assertThat(TestAuth.pairRequest(mvc, """
                {"code": "%s", "personId": "%s", "deviceName": "Tablet"}""".formatted(shown, memberPerson)))
                .hasStatus(201);
        // single use; a new code of the same person voids the previous unused one
        assertThat(TestAuth.pairRequest(mvc, """
                {"code": "%s", "personName": "Ktoś", "deviceName": "P"}""".formatted(shown))).hasStatus(403);
        String first = TestAuth.pairingCode(mvc, memberToken);
        TestAuth.pairingCode(mvc, memberToken);
        assertThat(TestAuth.pairRequest(mvc, """
                {"code": "%s", "personName": "Ktoś", "deviceName": "P"}""".formatted(first)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_pairing_code");
    }

    @Test
    void everyoneRenamesTheHouseholdAndThemselvesTheOwnerManagesOthers() {
        assertThat(send(HttpMethod.PATCH, "/v1/household", memberToken, "{\"name\": \"Nasz dom\"}")).hasStatusOk();
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + memberPerson, memberToken, "{\"name\": \"Anka\"}"))
                .hasStatusOk();
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + ownerPerson, memberToken, "{\"name\": \"X\"}"))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("owner_confirmation_required");
        assertThat(send(HttpMethod.DELETE, "/v1/household", memberToken, null)).hasStatus(403);

        // the owner on its own device: confirmed for 15 minutes, for several actions
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + memberPerson, ownerToken, "{\"name\": \"Ania\"}"))
                .hasStatusOk();
        String memberDevice = TestAuth.read(me(memberToken), "$.deviceId");
        assertThat(send(HttpMethod.PATCH, "/v1/household/devices/" + memberDevice, ownerToken, "{\"name\": \"Telefon Ani\"}"))
                .hasStatusOk();

        // expired: the owner logs in again on this device
        expire(ownerToken);
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + memberPerson, ownerToken, "{\"name\": \"A\"}"))
                .hasStatus(403);
        assertThat(confirm(ownerToken, TestAuth.ticket(mvc, ownerEmail))).hasStatusOk();
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + memberPerson, ownerToken, "{\"name\": \"A\"}"))
                .hasStatusOk();

        // on another person's device: the owner's login passes one action only; a member's own login does not
        assertThat(confirm(memberToken, TestAuth.ticket(mvc, TestAuth.testEmail("ania-" + sfx))))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("owner_identity_required");
        assertThat(confirm(memberToken, TestAuth.ticket(mvc, ownerEmail))).hasStatusOk();
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + ownerPerson, memberToken, "{\"name\": \"Bartosz\"}"))
                .hasStatusOk();
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + ownerPerson, memberToken, "{\"name\": \"B\"}"))
                .hasStatus(403);
    }

    @Test
    void leavingAndRemovingPersons() {
        assertThat(send(HttpMethod.DELETE, "/v1/me/person", ownerToken, null)).hasStatus(409)
                .bodyJson().extractingPath("$.error").isEqualTo("owner_cannot_leave");
        assertThat(send(HttpMethod.DELETE, "/v1/household/persons/" + ownerPerson, memberToken, null)).hasStatus(409);
        assertThat(send(HttpMethod.DELETE, "/v1/household/persons/" + memberPerson, ownerToken, null)).hasStatus(204);
        var removed = assertThat(send(HttpMethod.GET, "/v1/me", memberToken, null)).hasStatus(401).bodyJson();
        removed.extractingPath("$.error").isEqualTo("device_revoked");
        removed.extractingPath("$.reason").isEqualTo("person_removed");

        String other = TestAuth.read(TestAuth.pair(mvc, TestAuth.pairingCode(mvc, ownerToken), "Ola", "P"), "$.token");
        assertThat(send(HttpMethod.DELETE, "/v1/me/device", other, null)).hasStatus(204);
        assertThat(send(HttpMethod.GET, "/v1/me", other, null)).hasStatus(401)
                .bodyJson().extractingPath("$.reason").isEqualTo("device_revoked");
        assertThat(TestAuth.<List<String>>read(TestAuth.body(send(HttpMethod.GET, "/v1/household/persons", ownerToken,
                null)), "$[*].name")).containsExactly("Bartek", "Ola");
    }

    @Test
    void aFullHouseholdReplacesTheLeastRecentlyUsedDevice() {
        // 2 devices now; the free plan allows 10
        for (int i = 0; i < 8; i++) {
            TestAuth.pair(mvc, TestAuth.pairingCode(mvc, ownerToken), "Osoba " + i, "Telefon " + i);
        }
        String code = TestAuth.pairingCode(mvc, ownerToken);
        String preview = TestAuth.body(mvc.post().uri("/v1/auth/pair/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\": \"" + code + "\"}").exchange());
        assertThat(TestAuth.<Integer>read(preview, "$.household.devices.count")).isEqualTo(10);
        String candidate = TestAuth.read(preview, "$.household.devices.replaceCandidate.deviceId");

        var refused = TestAuth.pairRequest(mvc, """
                {"code": "%s", "personName": "Jedenasty", "deviceName": "P"}""".formatted(code));
        assertThat(refused).hasStatus(409).bodyJson().extractingPath("$.error").isEqualTo("device_limit_reached");
        assertThat(TestAuth.<String>read(TestAuth.body(refused), "$.replaceCandidate.deviceId")).isEqualTo(candidate);
        assertThat(TestAuth.pairRequest(mvc, """
                {"code": "%s", "personName": "Jedenasty", "deviceName": "P", "replaceDeviceId": "%s"}"""
                .formatted(code, candidate))).hasStatus(201);
        assertThat(jdbc.sql("SELECT revoked_at IS NOT NULL FROM device_token WHERE id = :id")
                .param("id", UUID.fromString(candidate)).query(Boolean.class).single()).isTrue();
        assertThat(devices()).isEqualTo(10);
    }

    @Test
    void parallelJoinsNeverExceedTheLimit() throws Exception {
        for (int i = 0; i < 7; i++) {
            TestAuth.pair(mvc, TestAuth.pairingCode(mvc, ownerToken), "Osoba " + i, "Telefon " + i);
        }
        assertThat(devices()).isEqualTo(9);
        // twelve valid codes of twelve persons, used at the same moment
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            UUID person = tx.execute(s -> tokens.createPerson(UUID.fromString(household), "Równoległy"));
            StringBuilder code = new StringBuilder();
            var random = new java.security.SecureRandom();
            for (int c = 0; c < HouseholdService.CODE_LENGTH; c++) {
                code.append(HouseholdService.CODE_ALPHABET.charAt(random.nextInt(HouseholdService.CODE_ALPHABET.length())));
            }
            jdbc.sql("""
                            INSERT INTO pairing_code (id, household_id, person_id, code_hash, expires_at)
                            VALUES (:id, :household, :person, :hash, now() + interval '1 hour')""")
                    .param("id", Ids.newId()).param("household", UUID.fromString(household)).param("person", person)
                    .param("hash", Hashing.sha256(code.toString())).update();
            codes.add(code.toString());
        }
        try (var pool = Executors.newFixedThreadPool(12)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (String code : codes) {
                Callable<Integer> join = () -> TestAuth.pairRequest(mvc, """
                        {"code": "%s", "personName": "Nowy", "deviceName": "P"}""".formatted(code))
                        .getResponse().getStatus();
                results.add(pool.submit(join));
            }
            List<Integer> statuses = new ArrayList<>();
            for (var result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
            assertThat(statuses).filteredOn(s -> s != 201).containsOnly(409);
        }
        assertThat(devices()).isEqualTo(10);
    }

    @Test
    void aNewPrimaryAddressMailsTheOldOneWhoCanUndoIt() {
        String a = "wlasciciel-" + sfx + "@example.org";
        String founded = TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ewa", "deviceName": "Pixel"}""".formatted(codeTicket(a))));
        String owner = TestAuth.read(founded, "$.token");
        String b = "nowy-" + sfx + "@example.org";

        // identity changes need a fresh confirmation each time
        assertThat(send(HttpMethod.POST, "/v1/household/logins", owner,
                "{\"ticket\": \"%s\", \"role\": \"backup\"}".formatted(codeTicket("zapas-" + sfx + "@example.org"))))
                .hasStatusOk();
        assertThat(send(HttpMethod.POST, "/v1/household/logins", owner,
                "{\"ticket\": \"%s\", \"role\": \"primary\"}".formatted(codeTicket(b)))).hasStatus(403)
                .bodyJson().extractingPath("$.error").isEqualTo("owner_confirmation_required");
        assertThat(confirm(owner, codeTicket(a))).hasStatusOk();
        var changed = send(HttpMethod.POST, "/v1/household/logins", owner,
                "{\"ticket\": \"%s\", \"role\": \"primary\"}".formatted(codeTicket(b)));
        assertThat(changed).hasStatusOk();
        assertThat(TestAuth.<List<String>>read(TestAuth.body(changed), "$[?(@.role == 'primary')].email"))
                .containsExactly(b);

        // the old address got a mail with the link (the latest mail to it); B cannot log in after the undo
        String token = null;
        for (var m : mail.to(a)) {
            String t = m.text().contains("/revert#") ? m.text().replaceAll("(?s).*?/revert#([A-Za-z0-9_-]+).*", "$1") : null;
            if (t != null && m.text().contains(b)) {
                token = t;
            }
        }
        assertThat(token).as("revert link in a mail to " + a).isNotNull();
        String revert = "{\"token\": \"%s\"}".formatted(token);
        assertThat(mvc.post().uri("/v1/auth/identity-change/revert").contentType(MediaType.APPLICATION_JSON)
                .content(revert)).hasStatus(204);
        assertThat(mvc.post().uri("/v1/auth/identity-change/revert").contentType(MediaType.APPLICATION_JSON)
                .content(revert)).hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_link");

        String logins = TestAuth.body(send(HttpMethod.GET, "/v1/household/logins", owner, null));
        assertThat(TestAuth.<List<String>>read(logins, "$[?(@.role == 'primary')].email")).containsExactly(a);
        assertThat(TestAuth.<List<String>>read(logins, "$[*].email")).doesNotContain(b);
        assertThat(TestAuth.<Object>read(me(owner), "$.ownerConfirmedUntil")).isNull();
    }

    private String googleTicket(String sub, String email) {
        String nonce = TestAuth.read(TestAuth.body(mvc.post().uri("/v1/auth/google/nonce").exchange()), "$.nonce");
        var signedIn = mvc.post().uri("/v1/auth/google").contentType(MediaType.APPLICATION_JSON)
                .content("{\"idToken\": \"%s\"}".formatted(google.token(sub, email, true, null, nonce))).exchange();
        assertThat(signedIn).hasStatusOk();
        return TestAuth.read(TestAuth.body(signedIn), "$.ticket");
    }

    private MvcTestResult newPrimary(String token, String ticket) {
        return send(HttpMethod.POST, "/v1/household/logins", token,
                "{\"ticket\": \"%s\", \"role\": \"primary\"}".formatted(ticket));
    }

    /** The newest mailed "To nie ja" token to the address. */
    private String revertToken(String email) {
        String token = null;
        for (var m : mail.to(email)) {
            if (m.text().contains("/revert#")) {
                token = m.text().replaceAll("(?s).*?/revert#([A-Za-z0-9_-]+).*", "$1");
            }
        }
        assertThat(token).as("revert link in a mail to " + email).isNotNull();
        return token;
    }

    private void revert(String token) {
        assertThat(mvc.post().uri("/v1/auth/identity-change/revert").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\": \"%s\"}".formatted(token))).hasStatus(204);
    }

    private List<String> primary(String token) {
        return TestAuth.read(TestAuth.body(send(HttpMethod.GET, "/v1/household/logins", token, null)),
                "$[?(@.role == 'primary')].kind");
    }

    /** Production, 2026-12-26: 500, the replaced Google login keeps its row (and unique {@code sub}) for 7 days. */
    @Test
    void aReplacedGoogleAccountCanBecomeThePrimaryAgain() {
        String sub = "again-" + sfx;
        String gmail = "again." + sfx + "@gmail.com";
        String a = "miedzy-" + sfx + "@example.org";
        String owner = TestAuth.read(TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Iza", "deviceName": "Pixel"}""".formatted(googleTicket(sub, gmail)))),
                "$.token");
        assertThat(newPrimary(owner, codeTicket(a))).hasStatusOk();
        String undoFirst = revertToken(gmail);
        assertThat(primary(owner)).containsExactly("email");

        assertThat(confirm(owner, codeTicket(a))).hasStatusOk();
        assertThat(newPrimary(owner, googleTicket(sub, gmail))).hasStatusOk();
        assertThat(primary(owner)).containsExactly("google");

        // undoing the second change brings the address back; the link of the first one still finds the Google login
        revert(revertToken(a));
        assertThat(primary(owner)).containsExactly("email");
        identities.deleteExpired();
        revert(undoFirst);
        assertThat(primary(owner)).containsExactly("google");
        assertThat(confirm(owner, googleTicket(sub, gmail))).hasStatusOk();
    }

    @Test
    void theCurrentGoogleAccountAsTheNewPrimaryChangesNothing() {
        String sub = "same-" + sfx;
        String gmail = "same." + sfx + "@gmail.com";
        String owner = TestAuth.read(TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Iza", "deviceName": "Pixel"}""".formatted(googleTicket(sub, gmail)))),
                "$.token");
        int mails = mail.to(gmail).size();
        assertThat(newPrimary(owner, googleTicket(sub, gmail))).hasStatusOk();
        assertThat(primary(owner)).containsExactly("google");
        assertThat(mail.to(gmail)).hasSize(mails);
    }

    @Test
    void promotingTheBackupSwapsTheRolesAndCanBeUndone() {
        String a = "glowny-" + sfx + "@example.org";
        String founded = TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ola", "deviceName": "Pixel"}""".formatted(codeTicket(a))));
        String owner = TestAuth.read(founded, "$.token");
        String b = "zapasowy-" + sfx + "@example.org";
        assertThat(send(HttpMethod.POST, "/v1/household/logins", owner,
                "{\"ticket\": \"%s\", \"role\": \"backup\"}".formatted(codeTicket(b)))).hasStatusOk();
        String backupId = TestAuth.<List<String>>read(TestAuth.body(send(HttpMethod.GET, "/v1/household/logins", owner,
                null)), "$[?(@.role == 'backup')].loginId").getFirst();

        assertThat(confirm(owner, codeTicket(a))).hasStatusOk();
        var promoted = send(HttpMethod.POST, "/v1/household/logins/" + backupId + "/promote", owner, null);
        assertThat(promoted).hasStatusOk();
        String logins = TestAuth.body(promoted);
        assertThat(TestAuth.<List<String>>read(logins, "$[?(@.role == 'primary')].email")).containsExactly(b);
        assertThat(TestAuth.<List<String>>read(logins, "$[?(@.role == 'backup')].email")).containsExactly(a);

        String token = null;
        for (var m : mail.to(a)) {
            if (m.text().contains("/revert#")) {
                token = m.text().replaceAll("(?s).*?/revert#([A-Za-z0-9_-]+).*", "$1");
            }
        }
        assertThat(token).isNotNull();
        assertThat(mvc.post().uri("/v1/auth/identity-change/revert").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\": \"%s\"}".formatted(token))).hasStatus(204);
        logins = TestAuth.body(send(HttpMethod.GET, "/v1/household/logins", owner, null));
        assertThat(TestAuth.<List<String>>read(logins, "$[?(@.role == 'primary')].email")).containsExactly(a);
        assertThat(TestAuth.<List<String>>read(logins, "$[?(@.role == 'backup')].email")).containsExactly(b);
    }

    @Test
    void theHandoverTakesTwoStepsAndCanBeUndone() {
        String a = "przekaz-" + sfx + "@example.org";
        String founded = TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Jan", "deviceName": "Pixel"}""".formatted(codeTicket(a))));
        String owner = TestAuth.read(founded, "$.token");
        String janPerson = TestAuth.read(founded, "$.me.personId");
        String next = TestAuth.pair(mvc, TestAuth.pairingCode(mvc, owner), "Zosia", "Galaxy");
        String nextToken = TestAuth.read(next, "$.token");
        String nextPerson = TestAuth.read(next, "$.me.personId");

        assertThat(send(HttpMethod.POST, "/v1/household/owner-transfer", owner,
                "{\"personId\": \"%s\"}".formatted(nextPerson))).hasStatusOk();
        // only the proposed person accepts, with its own login that has no household
        assertThat(send(HttpMethod.POST, "/v1/household/owner-transfer/accept", owner,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, TestAuth.testEmail("x-" + sfx))))).hasStatus(404);
        assertThat(send(HttpMethod.POST, "/v1/household/owner-transfer/accept", nextToken,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, ownerEmail)))).hasStatus(409)
                .bodyJson().extractingPath("$.error").isEqualTo("email_has_household");
        var accepted = send(HttpMethod.POST, "/v1/household/owner-transfer/accept", nextToken,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, TestAuth.testEmail("zosia-" + sfx))));
        assertThat(accepted).hasStatusOk();
        assertThat(TestAuth.<Boolean>read(TestAuth.body(accepted), "$.owner")).isTrue();
        assertThat(TestAuth.<Boolean>read(me(owner), "$.owner")).isFalse();
        assertThat(TestAuth.<List<String>>read(me(owner), "$.household.ownerLogins[*].email"))
                .containsExactly(TestAuth.testEmail("zosia-" + sfx));

        // the previous owner's address had the link: undoing restores Jan and his address
        String token = null;
        for (var m : mail.to(a)) {
            if (m.text().contains("Zosia") && m.text().contains("/revert#")) {
                token = m.text().replaceAll("(?s).*?/revert#([A-Za-z0-9_-]+).*", "$1");
            }
        }
        assertThat(token).isNotNull();
        assertThat(mvc.post().uri("/v1/auth/identity-change/revert").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\": \"%s\"}".formatted(token))).hasStatus(204);
        String after = me(owner);
        assertThat(TestAuth.<String>read(after, "$.household.ownerPersonId")).isEqualTo(janPerson);
        assertThat(TestAuth.<List<String>>read(after, "$.household.ownerLogins[*].email")).containsExactly(a);
    }

    @Test
    void aMigratedHouseholdIsClaimedByAFormerOwnerOnly() {
        UUID migrated = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, :name)").param("id", migrated)
                .param("name", "Migrated " + sfx).update();
        UUID former = tx.execute(s -> tokens.createPerson(migrated, "Stary właściciel"));
        jdbc.sql("UPDATE person SET former_owner = true WHERE id = :id").param("id", former).update();
        String formerToken = tx.execute(s -> tokens.issue(former, "Pixel", null).token());
        UUID plain = tx.execute(s -> tokens.createPerson(migrated, "Domownik"));
        String plainToken = tx.execute(s -> tokens.issue(plain, "Pixel", null).token());

        assertThat(TestAuth.<Boolean>read(me(formerToken), "$.canClaimOwner")).isTrue();
        assertThat(TestAuth.<Boolean>read(me(plainToken), "$.canClaimOwner")).isFalse();
        // owner actions wait for the claim
        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + former, plainToken, "{\"name\": \"X\"}"))
                .hasStatus(409).bodyJson().extractingPath("$.error").isEqualTo("owner_missing");

        assertThat(send(HttpMethod.POST, "/v1/household/claim-owner", plainToken,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, TestAuth.testEmail("plain-" + sfx)))))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("owner_claim_not_allowed");
        var claimed = send(HttpMethod.POST, "/v1/household/claim-owner", formerToken,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, TestAuth.testEmail("former-" + sfx))));
        assertThat(claimed).hasStatusOk();
        assertThat(TestAuth.<Boolean>read(TestAuth.body(claimed), "$.owner")).isTrue();
        assertThat(send(HttpMethod.POST, "/v1/household/claim-owner", formerToken,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, TestAuth.testEmail("again-" + sfx)))))
                .hasStatus(409).bodyJson().extractingPath("$.error").isEqualTo("owner_exists");
    }

    @Test
    void aPersonTheAdminRemovesLosesItsOpenHandover() {
        assertThat(send(HttpMethod.POST, "/v1/household/owner-transfer", ownerToken,
                "{\"personId\": \"%s\"}".formatted(memberPerson))).hasStatusOk();
        assertThat(TestAuth.read(me(ownerToken), "$.household.ownerTransfer.toPersonId").toString()).isEqualTo(memberPerson);

        assertThat(mvc.delete().uri("/v1/admin/persons/" + memberPerson).header("Authorization", TestAuth.adminBasic()))
                .hasStatus(204);
        assertThat(TestAuth.<Object>read(me(ownerToken), "$.household.ownerTransfer")).isNull();
    }

    @Test
    void idsOfAnotherHouseholdAreNotFound() {
        String other = TestAuth.found(mvc, TestAuth.testEmail("other-" + sfx), "Obcy");
        String otherPerson = TestAuth.read(other, "$.me.personId");
        String otherDevice = TestAuth.read(other, "$.me.deviceId");
        String otherLogin = TestAuth.read(other, "$.me.household.ownerLogins[0].loginId");

        assertThat(send(HttpMethod.PATCH, "/v1/household/persons/" + otherPerson, ownerToken, "{\"name\": \"X\"}"))
                .hasStatus(404);
        assertThat(send(HttpMethod.DELETE, "/v1/household/persons/" + otherPerson, ownerToken, null)).hasStatus(404);
        assertThat(send(HttpMethod.PATCH, "/v1/household/devices/" + otherDevice, ownerToken, "{\"name\": \"X\"}"))
                .hasStatus(404);
        assertThat(send(HttpMethod.DELETE, "/v1/household/devices/" + otherDevice, ownerToken, null)).hasStatus(404);
        assertThat(send(HttpMethod.DELETE, "/v1/household/logins/" + otherLogin, ownerToken, null)).hasStatus(404);
        assertThat(send(HttpMethod.POST, "/v1/household/logins/" + otherLogin + "/promote", ownerToken, null))
                .hasStatus(404);
        assertThat(send(HttpMethod.POST, "/v1/household/owner-transfer", ownerToken,
                "{\"personId\": \"%s\"}".formatted(otherPerson))).hasStatus(404);
        assertThat(TestAuth.<String>read(other, "$.me.personName")).isEqualTo("Obcy");
        assertThat(TestAuth.body(send(HttpMethod.GET, "/v1/household/persons", ownerToken, null)))
                .doesNotContain(otherPerson);
    }

    @Test
    void freeAiUsedByALoginFollowsItToANewHousehold() {
        String email = TestAuth.testEmail("ai-" + sfx);
        String first = TestAuth.found(mvc, email, "Ala");
        UUID firstHousehold = UUID.fromString(TestAuth.read(first, "$.me.household.householdId"));
        tx.executeWithoutResult(s -> {
            trace.record(firstHousehold);
            trace.record(firstHousehold);
        });
        assertThat(send(HttpMethod.DELETE, "/v1/household", TestAuth.read(first, "$.token"), null)).hasStatus(204);
        assertThat(purge.purgeHousehold(firstHousehold)).isTrue();

        String second = TestAuth.found(mvc, email, "Ala");
        assertThat(TestAuth.<Integer>read(second, "$.me.household.usage.aiCarried")).isEqualTo(2);
    }

    private int devices() {
        return jdbc.sql("""
                        SELECT count(*) FROM device_token d JOIN person p ON p.id = d.user_id
                        WHERE p.household_id = :household AND p.deleted_at IS NULL AND d.revoked_at IS NULL""")
                .param("household", UUID.fromString(household)).query(Integer.class).single();
    }
}
