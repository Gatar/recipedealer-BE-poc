package com.gatar.recipedealer.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestGoogle;
import com.gatar.recipedealer.TestMail;
import com.jayway.jsonpath.JsonPath;

/**
 * Logins give tickets (docs/accounts-simplification.md §4): e-mail codes (at most 2 valid, limits per address, MX
 * check, emergency switch), Google ID tokens with a signed single-use nonce, the address rules of §1, and the stage
 * test path.
 */
@IntegrationTest
class LoginTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    TestMail mail;

    @Autowired
    TestGoogle google;

    @Autowired
    LoginRateLimiter rateLimiter;

    @Autowired
    EmailCodes codes;

    @Autowired
    ServerSettings settings;

    @Autowired
    org.springframework.jdbc.core.simple.JdbcClient jdbc;

    String sfx;

    @BeforeEach
    void setUp() {
        sfx = UUID.randomUUID().toString().substring(0, 8);
        rateLimiter.reset();
    }

    @AfterEach
    void switchBack() {
        settings.setEmailLoginDisabled(false, "test");
        settings.setReviewLoginEnabled(false, "test");
        codes.reset();
    }

    private MvcTestResult start(String email) {
        return mvc.post().uri("/v1/auth/email/start").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"%s\"}".formatted(email)).exchange();
    }

    private MvcTestResult verify(String email, String code) {
        return mvc.post().uri("/v1/auth/email/verify").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"%s\", \"code\": \"%s\"}".formatted(email, code)).exchange();
    }

    private String nonce() {
        var result = mvc.post().uri("/v1/auth/google/nonce").exchange();
        assertThat(result).hasStatusOk();
        return JsonPath.read(TestAuth.body(result), "$.nonce");
    }

    private MvcTestResult googleSignIn(String idToken) {
        return mvc.post().uri("/v1/auth/google").contentType(MediaType.APPLICATION_JSON)
                .content("{\"idToken\": \"%s\"}".formatted(idToken)).exchange();
    }

    @Test
    void aMailedCodeGivesATicketOnce() {
        String email = "Ania." + sfx + "@example.org";
        assertThat(start(email)).hasStatus(202);
        String code = mail.code(email, 1);
        assertThat(mail.await(email, 1).subject()).contains("RecipeDealer");

        var ticket = verify(email, code);
        assertThat(ticket).hasStatusOk();
        String body = TestAuth.body(ticket);
        assertThat(JsonPath.<String>read(body, "$.ticket")).startsWith("rt_");
        assertThat(JsonPath.<String>read(body, "$.email")).isEqualTo(email);
        assertThat(JsonPath.<Object>read(body, "$.household")).isNull();
        assertThat(verify(email, code)).hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_code");
    }

    @Test
    void atMostTwoCodesAreValidAtOnce() {
        String email = "dwa-" + sfx + "@example.org";
        for (int i = 0; i < 3; i++) {
            assertThat(start(email)).hasStatus(202);
        }
        mail.await(email, 3);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM email_code
                        WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL AND expires_at > now()""")
                .param("key", email).query(Integer.class).single()).isEqualTo(2);
        // using one voids the other one; mails may arrive in any order, so try them all
        boolean used = false;
        for (int n = 1; n <= 3 && !used; n++) {
            used = verify(email, mail.code(email, n)).getResponse().getStatus() == 200;
        }
        assertThat(used).isTrue();
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM email_code
                        WHERE email_key = :key AND used_at IS NULL AND revoked_at IS NULL""")
                .param("key", email).query(Integer.class).single()).isZero();
    }

    @Test
    void wrongCodesAreCountedAndTheCodeDiesAfterFiveFailures() {
        String email = "zle-" + sfx + "@example.org";
        assertThat(start(email)).hasStatus(202);
        String code = mail.code(email, 1);
        String wrong = code.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 5; i++) {
            assertThat(verify(email, wrong)).hasStatus(403);
            rateLimiter.reset();
        }
        assertThat(verify(email, code)).hasStatus(403);
    }

    @Test
    void mailsPerAddressAreLimited() {
        String email = "limit-" + sfx + "@example.org";
        for (int i = 0; i < 5; i++) {
            assertThat(start(email)).hasStatus(202);
        }
        assertThat(start(email)).hasStatus(429);
        // the gmail.com rules: dots and +suffix are the same address
        String gmail = "ola." + sfx + "@gmail.com";
        for (int i = 0; i < 5; i++) {
            assertThat(start(i % 2 == 0 ? gmail : "ola" + sfx + "+x@googlemail.com")).hasStatus(202);
        }
        assertThat(start("o.l.a" + sfx + "@gmail.com")).hasStatus(429);
    }

    @Test
    void aDomainWithoutMailIsRefusedAndTheSwitchStopsCodes() {
        assertThat(start("x-" + sfx + "@nowhere.invalid")).hasStatus(422)
                .bodyJson().extractingPath("$.error").isEqualTo("email_domain_invalid");
        assertThat(start("not an address")).hasStatus(400);

        settings.setEmailLoginDisabled(true, "test");
        assertThat(start("switch-" + sfx + "@example.org")).hasStatus(503)
                .bodyJson().extractingPath("$.error").isEqualTo("email_login_disabled");
        assertThat(mvc.patch().uri("/v1/admin/login-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"emailLoginDisabled\": false}")).hasStatusOk()
                .bodyJson().extractingPath("$.emailLoginDisabled").isEqualTo(false);
        assertThat(start("switch-" + sfx + "@example.org")).hasStatus(202);
    }

    @Test
    void testAddressesGetNoMailAndTestTicketsOnlyForThem() {
        String email = TestAuth.testEmail("t-" + sfx);
        assertThat(start(email)).hasStatus(202);
        assertThat(mail.to(email)).isEmpty();
        assertThat(TestAuth.ticket(mvc, email)).startsWith("rt_");
        assertThat(mvc.post().uri("/v1/admin/test-tickets").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\": \"real-" + sfx + "@gmail.com\"}"))
                .hasStatus(403);
        assertThat(mvc.post().uri("/v1/admin/test-tickets").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"" + email + "\"}")).hasStatus(401);
    }

    @Test
    void theReviewersAddressLogsInWithItsFixedCodeOnlyWhileTheSwitchIsOn() {
        String email = "play.review@example.org";
        assertThat(start(email)).hasStatus(202);
        assertThat(mail.to(email)).isEmpty();
        // off by default: the fixed code is just a wrong code
        assertThat(verify(email, "246810")).hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_code");
        rateLimiter.reset();

        var on = mvc.patch().uri("/v1/admin/login-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"reviewLoginEnabled\": true}").exchange();
        assertThat(on).hasStatusOk();
        assertThat(JsonPath.<Boolean>read(TestAuth.body(on), "$.reviewLoginEnabled")).isTrue();
        assertThat(JsonPath.<Boolean>read(TestAuth.body(on), "$.reviewLoginConfigured")).isTrue();
        assertThat(JsonPath.<Boolean>read(TestAuth.body(on), "$.emailLoginDisabled")).isFalse();

        assertThat(verify(email, "135790")).hasStatus(403);
        rateLimiter.reset();
        // the code works again and again (several reviewers), in the address's other spellings too
        for (String spelling : new String[] {email, "Play.Review@example.org"}) {
            var ticket = verify(spelling, "246 810");
            assertThat(ticket).hasStatusOk();
            assertThat(JsonPath.<String>read(TestAuth.body(ticket), "$.ticket")).startsWith("rt_");
        }
        // another address cannot use it
        assertThat(verify("other-" + sfx + "@example.org", "246810")).hasStatus(403);
        assertThat(mvc.patch().uri("/v1/admin/login-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{}")).hasStatus(400);
    }

    @Test
    void googleSignInNeedsAFreshNonceOnce() {
        String nonce = nonce();
        String token = google.token("sub-" + sfx, "g." + sfx + "@gmail.com", true, null, nonce);
        var first = googleSignIn(token);
        assertThat(first).hasStatusOk();
        assertThat(JsonPath.<String>read(TestAuth.body(first), "$.email")).isEqualTo("g." + sfx + "@gmail.com");
        // the same nonce again (a replayed token)
        assertThat(googleSignIn(google.token("sub-" + sfx, "g." + sfx + "@gmail.com", true, null, nonce)))
                .hasStatus(403).bodyJson().extractingPath("$.error").isEqualTo("invalid_google_token");
        // a forged nonce, an unverified address, an unknown token
        assertThat(googleSignIn(google.token("sub-" + sfx, "g@gmail.com", true, null, "abc.99999999999.def")))
                .hasStatus(403);
        assertThat(googleSignIn(google.token("sub-" + sfx, "g@gmail.com", false, null, nonce()))).hasStatus(403);
        assertThat(googleSignIn("garbage")).hasStatus(403);
    }

    @Test
    void googleAndMailCodeOpenTheSameHouseholdOnlyForTrustedAddresses() {
        // a Gmail account: the code sent to its address opens its household too (§1)
        String gmail = "dom." + sfx + "@gmail.com";
        String ticket = JsonPath.read(TestAuth.body(googleSignIn(
                google.token("gsub-" + sfx, gmail, true, null, nonce()))), "$.ticket");
        String session = TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Gosia", "deviceName": "Pixel"}""".formatted(ticket)));
        String household = JsonPath.read(session, "$.me.household.householdId");

        assertThat(start("dom" + sfx + "@gmail.com")).hasStatus(202);
        var viaCode = verify("dom" + sfx + "@gmail.com", mail.code("dom" + sfx + "@gmail.com", 1));
        assertThat(JsonPath.<String>read(TestAuth.body(viaCode), "$.household.householdId")).isEqualTo(household);

        // a Google account at another provider: its address does not open the household by code, and is taken
        String other = "konto-" + sfx + "@example.org";
        String otherTicket = JsonPath.read(TestAuth.body(googleSignIn(
                google.token("osub-" + sfx, other, true, null, nonce()))), "$.ticket");
        assertThat(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Olek", "deviceName": "Pixel"}""".formatted(otherTicket)))
                .hasStatus(201);
        assertThat(start(other)).hasStatus(202);
        String byCode = TestAuth.body(verify(other, mail.code(other, 1)));
        assertThat(JsonPath.<Object>read(byCode, "$.household")).isNull();
        assertThat(JsonPath.<Boolean>read(byCode, "$.addressTaken")).isTrue();
        assertThat(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Olek", "deviceName": "Pixel"}"""
                .formatted(JsonPath.<String>read(byCode, "$.ticket")))).hasStatus(409)
                .bodyJson().extractingPath("$.error").isEqualTo("email_has_household");
    }
}
