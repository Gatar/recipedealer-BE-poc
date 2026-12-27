package com.gatar.recipedealer.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestCaptures;
import com.gatar.recipedealer.auth.AdminAuthRateLimiter;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.processing.JobWorker;
import com.jayway.jsonpath.JsonPath;

@IntegrationTest
class AdminDashboardTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JobWorker worker;

    @Autowired
    AdminAuthRateLimiter rateLimiter;

    String sfx;
    String token;
    UUID recipeId;
    UUID pending;

    @BeforeEach
    void setUp() {
        rateLimiter.reset();
        sfx = UUID.randomUUID().toString().substring(0, 8);
        token = TestAuth.enroll(mvc, "Dash-" + sfx, "phone");
        recipeId = TestCaptures.newRecipe(mvc, token, worker,
                TestCaptures.webCapture(UUID.randomUUID(), "https://dash-" + sfx + ".pl/x", "Pierogi panel " + sfx));
        pending = TestCaptures.upload(mvc, token,
                TestCaptures.webCapture(UUID.randomUUID(), "https://dash-" + sfx + ".pl/y", "Czeka panel " + sfx));
        worker.drain();
    }

    private MvcTestResult get(String uri, Object... vars) {
        return mvc.get().uri(uri, vars).header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
    }

    @Test
    void theDashboardPageNeedsTheAdminLoginWithoutUsingUpTheFailureBudget() {
        // more requests without credentials than the failure budget allows: they must not block the admin
        for (int i = 0; i < 10; i++) {
            var anonymous = mvc.get().uri("/admin/").exchange();
            assertThat(anonymous).hasStatus(401);
            assertThat(anonymous.getResponse().getHeader(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Basic");
        }
        // MockMvc does not follow the forward to the static page, so check both steps
        assertThat(get("/admin/")).hasStatusOk().hasForwardedUrl("/admin/index.html");
        assertThat(get("/admin")).hasStatusOk().hasForwardedUrl("/admin/index.html");
        var page = get("/admin/index.html");
        assertThat(page).hasStatusOk();
        assertThat(TestAuth.body(page)).contains("panel admina");
        assertThat(get("/admin/admin.js")).hasStatusOk();
        assertThat(page.getResponse().getHeader("Content-Security-Policy")).contains("default-src 'self'");
    }

    @Test
    void changesFromAnotherSiteAreRefused() {
        String body = "{\"name\": \"Default household\"}";
        var foreign = mvc.patch().uri("/v1/admin/households/{id}", Households.DEFAULT_ID)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).header(HttpHeaders.ORIGIN, "https://evil.example")
                .contentType(MediaType.APPLICATION_JSON).content(body).exchange();
        assertThat(foreign).hasStatus(403);
        assertThat(TestAuth.body(foreign)).contains("cross_origin");
        assertThat(mvc.patch().uri("/v1/admin/households/{id}", Households.DEFAULT_ID)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).header(HttpHeaders.ORIGIN, "http://localhost")
                .contentType(MediaType.APPLICATION_JSON).content(body)).hasStatusOk();
        // reading from another site is not blocked here (the browser does not let that site see the answer)
        assertThat(mvc.get().uri("/v1/admin/overview").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .header(HttpHeaders.ORIGIN, "https://evil.example")).hasStatusOk();
    }

    @Test
    void overviewCountsEverything() {
        String overview = TestAuth.body(get("/v1/admin/overview"));
        assertThat(JsonPath.<Integer>read(overview, "$.recipes")).isPositive();
        assertThat(JsonPath.<Integer>read(overview, "$.capturesByStatus.needs_decision")).isPositive();
        assertThat(JsonPath.<Object>read(overview, "$.llmCostTotalUsd")).isNotNull();
    }

    @Test
    void personsAreListedRenamedAndRemoved() {
        String persons = TestAuth.body(get("/v1/admin/persons?householdId={h}", Households.DEFAULT_ID));
        List<String> ids = JsonPath.read(persons, "$[?(@.name == 'Dash-" + sfx + "')].personId");
        assertThat(ids).hasSize(1);
        var renamed = mvc.patch().uri("/v1/admin/persons/{id}", ids.getFirst())
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"Dash2-" + sfx + "\"}").exchange();
        assertThat(renamed).hasStatusOk();
        assertThat(JsonPath.<String>read(TestAuth.body(renamed), "$.name")).isEqualTo("Dash2-" + sfx);
        assertThat(JsonPath.<Boolean>read(TestAuth.body(renamed), "$.owner")).isFalse();
        assertThat(mvc.patch().uri("/v1/admin/persons/{id}", UUID.randomUUID())
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"X\"}")).hasStatus(404);

        String other = TestAuth.body(TestAuth.enrollRequest(mvc, "Gone-" + sfx, "phone"));
        assertThat(mvc.delete().uri("/v1/admin/persons/{id}", JsonPath.<String>read(other, "$.personId"))
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())).hasStatus(204);
        assertThat(mvc.get().uri("/v1/health").header(HttpHeaders.AUTHORIZATION,
                TestAuth.bearer(JsonPath.read(other, "$.token")))).hasStatus(401);
        assertThat(mvc.delete().uri("/v1/admin/persons/{id}", UUID.randomUUID())
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())).hasStatus(404);
    }

    @Test
    void recipesAreSearchedAndShownWithTheirHistory() {
        String list = TestAuth.body(get("/v1/admin/recipes?q={q}", "pierogi PANEL " + sfx));
        assertThat(JsonPath.<List<String>>read(list, "$[*].recipeId")).containsExactly(recipeId.toString());
        String detail = TestAuth.body(get("/v1/admin/recipes/{id}", recipeId));
        assertThat(JsonPath.<String>read(detail, "$.recipe.title")).isEqualTo("Pierogi panel " + sfx);
        assertThat(JsonPath.<String>read(detail, "$.recipe.householdName")).isEqualTo("Default household");
        assertThat(JsonPath.<List<String>>read(detail, "$.urls")).containsExactly("https://dash-" + sfx + ".pl/x");
        assertThat(JsonPath.<Integer>read(detail, "$.revisions.length()")).isEqualTo(1);
        assertThat(JsonPath.<String>read(detail, "$.content.title")).isEqualTo("Pierogi panel " + sfx);
        assertThat(get("/v1/admin/recipes/{id}", UUID.randomUUID())).hasStatus(404);
    }

    @Test
    void capturesAreFilteredByState() {
        String waiting = TestAuth.body(get("/v1/admin/captures?status=needs_decision&householdId={h}", Households.DEFAULT_ID));
        assertThat(waiting).contains(pending.toString());
        assertThat(JsonPath.<List<String>>read(waiting, "$[*].status")).containsOnly("needs_decision");
        assertThat(TestAuth.body(get("/v1/admin/captures?status=done"))).doesNotContain(pending.toString());
        String all = TestAuth.body(get("/v1/admin/captures"));
        assertThat(JsonPath.<List<String>>read(all, "$[?(@.captureId == '" + pending + "')].personName"))
                .containsExactly("Dash-" + sfx);
    }

    @Test
    void costsAndBlobsAreAvailable() {
        assertThat(get("/v1/admin/llm-costs?months=3")).hasStatusOk();
        assertThat(get("/v1/admin/llm-costs?months=0")).hasStatus(400);
        assertThat(get("/v1/admin/blobs/{sha}", "a".repeat(64))).hasStatus(404);
        assertThat(get("/v1/admin/blobs/{sha}", "nope")).hasStatus(404);
    }

    @Test
    void theAdminMarksATesterHouseholdAndTheAppDoesNotSeeIt() {
        String created = TestAuth.body(admin(mvc.post().uri("/v1/admin/households"), "{\"name\": \"Tester " + sfx + "\"}"));
        String id = JsonPath.read(created, "$.householdId");
        assertThat(JsonPath.<Boolean>read(created, "$.tester")).as("off by default").isFalse();

        var marked = admin(mvc.patch().uri("/v1/admin/households/{id}", id), "{\"tester\": true}");
        assertThat(marked).hasStatusOk();
        assertThat(JsonPath.<Boolean>read(TestAuth.body(marked), "$.tester")).isTrue();
        assertThat(JsonPath.<String>read(TestAuth.body(marked), "$.name")).isEqualTo("Tester " + sfx);
        // another edit keeps the mark
        assertThat(admin(mvc.patch().uri("/v1/admin/households/{id}", id), "{\"name\": \"Inny " + sfx + "\"}")).hasStatusOk();
        assertThat(JsonPath.<List<Boolean>>read(TestAuth.body(get("/v1/admin/households")),
                "$[?(@.householdId == '" + id + "')].tester")).containsExactly(true);

        for (String wrong : List.of("\"yes\"", "null", "1")) {
            assertThat(admin(mvc.patch().uri("/v1/admin/households/{id}", id), "{\"tester\": " + wrong + "}")).hasStatus(400);
        }
        assertThat(JsonPath.<Boolean>read(TestAuth.body(
                admin(mvc.patch().uri("/v1/admin/households/{id}", id), "{\"tester\": false}")), "$.tester")).isFalse();

        var me = mvc.get().uri("/v1/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange();
        assertThat(me).hasStatusOk();
        assertThat(TestAuth.body(me)).doesNotContain("\"tester\"");
    }

    private MvcTestResult admin(MockMvcTester.MockMvcRequestBuilder request, String body) {
        return request.header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).contentType(MediaType.APPLICATION_JSON)
                .content(body).exchange();
    }
}
