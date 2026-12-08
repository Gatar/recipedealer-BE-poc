package com.gatar.recipedealer.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestCaptures;
import com.gatar.recipedealer.TestLimits;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.llm.LlmTestConfiguration;
import com.gatar.recipedealer.llm.StubClaudeClient;
import com.gatar.recipedealer.processing.JobWorker;
import com.gatar.recipedealer.processing.WaitingCaptures;
import com.jayway.jsonpath.JsonPath;

import tools.jackson.databind.node.ObjectNode;

/**
 * Plans, limits and the AI ledger (stage 1 of the account rework): reservations under concurrency, the recipe limit
 * before an AI step, misses, credits, premium, waiting captures that start again, hanging reservations, and the
 * admin's plans, overrides, template and history.
 */
@IntegrationTest
@TestPropertySource(properties = "recipedealer.llm.api-key=test-key")
@Import(LlmTestConfiguration.class)
class PlanLimitsTest {

    static final String HAIKU = "claude-haiku-5-5";
    static final String SONNET = "claude-sonnet-5-5";

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JobWorker worker;

    @Autowired
    StubClaudeClient claude;

    @Autowired
    DeviceTokenService tokens;

    @Autowired
    WaitingCaptures waiting;

    @Autowired
    AiLedger ledger;

    @Autowired
    Flyway flyway;

    String sfx;
    UUID household;
    String token;

    @BeforeEach
    void setUp() {
        worker.drain();
        claude.reset();
        sfx = UUID.randomUUID().toString().substring(0, 8);
        household = TestLimits.household(jdbc, "Plan " + sfx);
        token = tokens.enroll(household, "Plan-" + sfx, "phone").token();
    }

    /** A capture the heuristic cannot read, so it needs AI. */
    private UUID uploadForAi(String slug) {
        ObjectNode capture = TestCaptures.webCapture(UUID.randomUUID(), "https://plan-" + sfx + ".pl/" + slug,
                "Sernik " + slug + " " + sfx);
        capture.withObject("recipe").putArray("stepGroups");
        capture.withObject("recipe").putArray("ingredientGroups");
        return TestCaptures.upload(mvc, token, capture);
    }

    private UUID readableRecipe(String slug) {
        return TestCaptures.newRecipe(mvc, token, worker,
                TestCaptures.webCapture(UUID.randomUUID(), "https://plan-" + sfx + ".pl/" + slug, "Gotowy " + slug + " " + sfx));
    }

    private void used(int count) {
        for (int i = 0; i < count; i++) {
            jdbc.sql("""
                            INSERT INTO ai_ledger (id, household_id, kind, state, covered_by, capture_id)
                            VALUES (:id, :household, 'usage', 'used', 'plan', :capture)""")
                    .param("id", Ids.newId()).param("household", household).param("capture", UUID.randomUUID()).update();
        }
    }

    private String state(UUID captureId) {
        return TestAuth.body(TestCaptures.status(mvc, token, captureId));
    }

    private String status(UUID captureId) {
        return JsonPath.read(state(captureId), "$.status");
    }

    private int ledger(String condition) {
        return jdbc.sql("SELECT count(*) FROM ai_ledger WHERE household_id = :household AND " + condition)
                .param("household", household).query(Integer.class).single();
    }

    private String me() {
        return TestAuth.body(mvc.get().uri("/v1/me").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange());
    }

    private MvcTestResult admin(String method, String uri, String body, Object... vars) {
        var request = switch (method) {
            case "GET" -> mvc.get().uri(uri, vars);
            case "POST" -> mvc.post().uri(uri, vars);
            case "PATCH" -> mvc.patch().uri(uri, vars);
            case "DELETE" -> mvc.delete().uri(uri, vars);
            default -> throw new IllegalArgumentException(method);
        };
        request = request.header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic());
        if (body != null) {
            request = request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return request.exchange();
    }

    @Test
    void thirtyCapturesAtOnceAtNineOfTenGiveExactlyOneAiRecipe() throws Exception {
        used(9);
        for (int i = 0; i < 30; i++) {
            claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Sernik z AI " + i + " " + sfx, 100, 0, 0, 100));
        }
        List<UUID> captures = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            captures.add(uploadForAi("rownolegle-" + i));
        }

        ExecutorService pool = Executors.newFixedThreadPool(30);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> runs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            runs.add(pool.submit(() -> {
                start.await();
                return worker.runOnce();
            }));
        }
        start.countDown();
        for (Future<Boolean> run : runs) {
            run.get(2, TimeUnit.MINUTES);
        }
        pool.shutdown();
        worker.drain();

        assertThat(claude.requests).hasSize(1);
        assertThat(ledger("kind = 'usage'")).isEqualTo(10);
        assertThat(ledger("kind = 'usage' AND state = 'reserved'")).isZero();
        assertThat(captures.stream().map(this::state).filter(view -> view.contains("LLM_BUDGET_EXCEEDED"))).hasSize(29);
        assertThat(JsonPath.<Integer>read(me(), "$.household.usage.aiTotal")).isEqualTo(10);
        assertThat(JsonPath.<Integer>read(me(), "$.household.limits.aiTotal")).isEqualTo(10);
    }

    @Test
    void atTheRecipeLimitNoAiIsSpentAndAWaitingCaptureStartsAgainOnceARecipeIsDeleted() {
        TestLimits.set(jdbc, household, Limit.RECIPES, 3);
        readableRecipe("pierwszy");
        UUID second = readableRecipe("drugi");
        claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Sernik z AI 1 " + sfx, 100, 0, 0, 100));
        UUID a = uploadForAi("a");
        UUID b = uploadForAi("b");
        worker.drain();

        // 2 recipes + 1 capture being read = the limit of 3: the other capture waits without an AI reading
        assertThat(claude.requests).hasSize(1);
        List<UUID> both = List.of(a, b);
        UUID read = both.stream().filter(id -> status(id).equals("needs_decision")).findFirst().orElseThrow();
        UUID waits = read.equals(a) ? b : a;
        assertThat(status(waits)).isEqualTo("needs_attention");
        assertThat(JsonPath.<String>read(state(waits), "$.reason")).isEqualTo("RECIPE_LIMIT_REACHED");
        assertThat(ledger("kind = 'usage' AND state = 'used'")).isEqualTo(1);

        assertThat(TestCaptures.resolve(mvc, token, read, "{\"action\":\"NEW\"}")).hasStatusOk();
        assertThat(waiting.resume()).isZero(); // 3 of 3

        deleteRecipe(second);
        claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Sernik z AI 2 " + sfx, 100, 0, 0, 100));
        assertThat(waiting.resume()).isEqualTo(1);
        worker.drain();
        assertThat(claude.requests).hasSize(2);
        assertThat(status(waits)).isEqualTo("needs_decision");
        assertThat(ledger("kind = 'usage' AND state = 'used'")).isEqualTo(2);
    }

    @Test
    void aStoredNewDecisionWaitingForTheLimitIsAppliedOnceThereIsRoom() {
        TestLimits.set(jdbc, household, Limit.RECIPES, 1);
        List<UUID> captures = new ArrayList<>();
        for (String slug : List.of("jeden", "dwa")) {
            UUID capture = TestCaptures.upload(mvc, token,
                    TestCaptures.webCapture(UUID.randomUUID(), "https://plan-" + sfx + ".pl/" + slug, slug + " " + sfx));
            assertThat(TestCaptures.resolve(mvc, token, capture, "{\"action\":\"NEW\"}")).hasStatusOk();
            captures.add(capture);
        }
        worker.drain();
        UUID waits = captures.stream().filter(id -> state(id).contains("RECIPE_LIMIT_REACHED")).findFirst().orElseThrow();
        assertThat(waiting.resume()).isZero();

        jdbc.sql("UPDATE recipe SET deleted_at = now() WHERE household_id = :h").param("h", household).update();
        assertThat(waiting.resume()).isEqualTo(1);
        assertThat(status(waits)).isEqualTo("done");
    }

    @Test
    void atTheRecipeLimitAnExistingRecipeCanStillBeReadAgainWithAi() {
        TestLimits.set(jdbc, household, Limit.RECIPES, 1);
        UUID capture = TestCaptures.upload(mvc, token,
                TestCaptures.webCapture(UUID.randomUUID(), "https://plan-" + sfx + ".pl/istniejacy", "Istniejący " + sfx));
        assertThat(TestCaptures.resolve(mvc, token, capture, "{\"action\":\"NEW\"}")).hasStatusOk();
        worker.drain();
        assertThat(status(capture)).isEqualTo("done");

        claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Istniejący z AI " + sfx, 100, 0, 0, 100));
        var reprocessed = admin("POST", "/v1/admin/llm-extractions", "{\"captureIds\": [\"" + capture + "\"]}");
        assertThat(JsonPath.<List<String>>read(TestAuth.body(reprocessed), "$.queued")).containsExactly(capture.toString());
        worker.drain();
        assertThat(claude.requests).hasSize(1);
        assertThat(ledger("kind = 'usage' AND state = 'used'")).isEqualTo(1);

        // a capture that would make a new recipe is not read
        UUID other = uploadForAi("nowy");
        worker.drain();
        assertThat(claude.requests).hasSize(1);
        assertThat(JsonPath.<String>read(state(other), "$.reason")).isEqualTo("RECIPE_LIMIT_REACHED");
    }

    /** Marks the recipe deleted (what DELETE /v1/recipes/{id} does before the purge). */
    private void deleteRecipe(UUID recipeId) {
        jdbc.sql("UPDATE recipe SET deleted_at = now() WHERE id = :id").param("id", recipeId).update();
    }

    @Test
    void aReadingWithoutRecipeIsAMissAndTooManyMissesStopAi() {
        TestLimits.set(jdbc, household, Limit.MISSES_PER_DAY, 1);
        claude.willAnswer(HAIKU, StubClaudeClient.response(HAIKU, "end_turn", "{\"recipeFound\": false}", 10, 0, 0, 5));
        claude.willAnswer(SONNET, StubClaudeClient.response(SONNET, "end_turn", "{\"recipeFound\": false}", 10, 0, 0, 5));
        UUID nothing = uploadForAi("nic");
        worker.drain();
        assertThat(JsonPath.<String>read(state(nothing), "$.reason")).isEqualTo("AWAITING_EXTRACTION");
        assertThat(ledger("kind = 'miss'")).isEqualTo(1);
        assertThat(ledger("kind = 'usage'")).isZero();
        assertThat(JsonPath.<Integer>read(me(), "$.household.usage.aiMissesToday")).isEqualTo(1);

        UUID next = uploadForAi("nastepny");
        worker.drain();
        assertThat(claude.requests).hasSize(2);
        assertThat(JsonPath.<String>read(state(next), "$.reason")).isEqualTo("LLM_BUDGET_EXCEEDED");
        assertThat(JsonPath.<String>read(state(next), "$.message")).contains("no recipe in the last 24 hours");

        // a day later the miss no longer counts: the capture is read on its own
        jdbc.sql("UPDATE ai_ledger SET created_at = now() - interval '25 hours' WHERE household_id = :h AND kind = 'miss'")
                .param("h", household).update();
        claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Sernik później " + sfx, 100, 0, 0, 100));
        assertThat(waiting.resume()).isEqualTo(1);
        worker.drain();
        assertThat(status(next)).isEqualTo("needs_decision");
    }

    @Test
    void anErrorGivesTheReservationBack() {
        claude.willAnswer(HAIKU, StubClaudeClient.error(com.gatar.recipedealer.llm.LlmException.Kind.UNAVAILABLE,
                "authentication_error", 401));
        UUID capture = uploadForAi("blad");
        worker.drain();
        assertThat(JsonPath.<String>read(state(capture), "$.reason")).isEqualTo("LLM_UNAVAILABLE");
        assertThat(ledger("kind = 'usage'")).isZero();
        assertThat(ledger("kind = 'miss'")).isZero();
    }

    @Test
    void creditsAndPremiumGoBeyondTheFreeAllowance() {
        TestLimits.set(jdbc, household, Limit.AI_TOTAL, 1);
        used(1);
        UUID capture = uploadForAi("kredyt");
        worker.drain();
        assertThat(claude.requests).isEmpty();
        assertThat(JsonPath.<String>read(state(capture), "$.message")).contains("AI recipes of its plan");

        var granted = admin("POST", "/v1/admin/households/{id}/ai-grants", "{\"amount\": 1, \"note\": \"test\"}", household);
        assertThat(granted).hasStatus(201);
        assertThat(JsonPath.<Integer>read(TestAuth.body(granted), "$.usage.aiCredits")).isEqualTo(1);
        claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Sernik z kredytu " + sfx, 100, 0, 0, 100));
        assertThat(waiting.resume()).isEqualTo(1);
        worker.drain();
        assertThat(status(capture)).isEqualTo("needs_decision");
        assertThat(ledger("kind = 'usage' AND covered_by = 'credit'")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(me(), "$.household.usage.aiCredits")).isZero();

        // premium: 50 AI recipes per month, no total limit
        TestLimits.unset(jdbc, household, Limit.AI_TOTAL);
        var premium = admin("POST", "/v1/admin/households/{id}/entitlements",
                "{\"endsAt\": \"2099-01-01T00:00:00Z\", \"note\": \"tester\"}", household);
        assertThat(premium).hasStatus(201);
        assertThat(JsonPath.<String>read(TestAuth.body(premium), "$.plan")).isEqualTo("premium");
        String me = me();
        assertThat(JsonPath.<String>read(me, "$.household.plan")).isEqualTo("premium");
        assertThat(JsonPath.<String>read(me, "$.household.premiumUntil")).startsWith("2099-01-01");
        assertThat(JsonPath.<Object>read(me, "$.household.limits.aiTotal")).isNull();
        assertThat(JsonPath.<Integer>read(me, "$.household.limits.aiMonthly")).isEqualTo(50);
        assertThat(JsonPath.<Integer>read(me, "$.household.limits.recipes")).isEqualTo(1000);
        claude.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Sernik premium " + sfx, 100, 0, 0, 100));
        UUID more = uploadForAi("premium");
        worker.drain();
        assertThat(status(more)).isEqualTo("needs_decision");

        String entitlement = JsonPath.read(TestAuth.body(premium), "$.entitlements[0].entitlementId");
        assertThat(admin("DELETE", "/v1/admin/households/{id}/entitlements/{e}", null, household, entitlement))
                .hasStatus(204);
        assertThat(JsonPath.<String>read(me(), "$.household.plan")).isEqualTo("free");
        assertThat(admin("DELETE", "/v1/admin/households/{id}/entitlements/{e}", null, household, entitlement))
                .hasStatus(404);
        assertThat(admin("POST", "/v1/admin/households/{id}/ai-grants", "{\"amount\": 0}", household)).hasStatus(400);
        assertThat(admin("POST", "/v1/admin/households/{id}/entitlements", "{\"endsAt\": \"2001-01-01T00:00:00Z\"}",
                household)).hasStatus(400);
    }

    @Test
    void aHangingReservationIsRemovedWithAnAlarm() {
        UUID capture = uploadForAi("wisi");
        jdbc.sql("DELETE FROM job WHERE capture_id = :id").param("id", capture).update();
        jdbc.sql("UPDATE capture_state SET status = 'processing' WHERE capture_id = :id").param("id", capture).update();
        jdbc.sql("""
                        INSERT INTO ai_ledger (id, household_id, kind, state, covered_by, capture_id, created_at)
                        VALUES (:id, :household, 'usage', 'reserved', 'plan', :capture, now() - interval '31 minutes')""")
                .param("id", Ids.newId()).param("household", household).param("capture", capture).update();
        UUID fresh = uploadForAi("swieza");
        jdbc.sql("DELETE FROM job WHERE capture_id = :id").param("id", fresh).update();
        jdbc.sql("""
                        INSERT INTO ai_ledger (id, household_id, kind, state, covered_by, capture_id, created_at)
                        VALUES (:id, :household, 'usage', 'reserved', 'plan', :capture, now() - interval '5 minutes')""")
                .param("id", Ids.newId()).param("household", household).param("capture", fresh).update();

        assertThat(waiting.sweepReservations()).isEqualTo(1);

        assertThat(ledger("kind = 'usage'")).isEqualTo(1);
        assertThat(JsonPath.<String>read(state(capture), "$.reason")).isEqualTo("PROCESSING_FAILED");
        String alarms = TestAuth.body(admin("GET", "/v1/admin/alarms", null));
        List<String> ids = JsonPath.read(alarms, "$[?(@.captureId == '" + capture + "')].alarmId");
        assertThat(ids).hasSize(1);
        assertThat(JsonPath.<List<String>>read(alarms, "$[?(@.captureId == '" + capture + "')].kind"))
                .containsExactly(Alarms.HANGING_RESERVATION);
        assertThat(admin("POST", "/v1/admin/alarms/{id}/resolve", null, ids.getFirst())).hasStatus(204);
        alarms = TestAuth.body(admin("GET", "/v1/admin/alarms", null));
        assertThat(JsonPath.<List<String>>read(alarms, "$[?(@.captureId == '" + capture + "')].resolvedAt")).hasSize(1)
                .doesNotContainNull();
        assertThat(admin("POST", "/v1/admin/alarms/{id}/resolve", null, UUID.randomUUID())).hasStatus(404);
    }

    @Test
    void theMonthIsTheCalendarMonthInPolishTime() {
        String monthStart = "(date_trunc('month', now() AT TIME ZONE 'Europe/Warsaw') AT TIME ZONE 'Europe/Warsaw')";
        for (String offset : List.of("+ interval '1 minute'", "- interval '1 minute'")) {
            jdbc.sql("""
                            INSERT INTO ai_ledger (id, household_id, kind, state, covered_by, capture_id, created_at)
                            VALUES (:id, :household, 'usage', 'used', 'plan', :capture, %s %s)""".formatted(monthStart, offset))
                    .param("id", Ids.newId()).param("household", household).param("capture", UUID.randomUUID()).update();
        }
        var usage = ledger.usage(household);
        assertThat(usage.aiTotal()).isEqualTo(2);
        assertThat(usage.aiThisMonth()).isEqualTo(1);
    }

    @Test
    void theAdminEditsPlansOverridesAndTheTemplateWithHistory() {
        String plans = TestAuth.body(admin("GET", "/v1/admin/plans", null));
        assertThat(JsonPath.<Integer>read(plans, "$.plans.free.recipes")).isEqualTo(25);
        assertThat(JsonPath.<Integer>read(plans, "$.plans.free.aiTotal")).isEqualTo(10);
        assertThat(JsonPath.<Double>read(plans, "$.plans.free.llmBudgetUsd")).isEqualTo(0.5);
        assertThat(JsonPath.<Integer>read(plans, "$.plans.premium.aiMonthly")).isEqualTo(50);
        assertThat(JsonPath.<Double>read(plans, "$.plans.premium.llmBudgetUsd")).isEqualTo(5.0);

        try {
            var changed = admin("PATCH", "/v1/admin/plans/free", "{\"aiTotal\": 12}");
            assertThat(changed).hasStatusOk();
            assertThat(JsonPath.<Integer>read(TestAuth.body(changed), "$.plans.free.aiTotal")).isEqualTo(12);
            assertThat(JsonPath.<Integer>read(me(), "$.household.limits.aiTotal")).isEqualTo(12);
            assertThat(JsonPath.<String>read(TestAuth.body(changed), "$.changes[0].limit")).isEqualTo("aiTotal");
            assertThat(JsonPath.<String>read(TestAuth.body(changed), "$.changes[0].oldValue")).isEqualTo("10");
            assertThat(JsonPath.<String>read(TestAuth.body(changed), "$.changes[0].newValue")).isEqualTo("12");
            assertThat(JsonPath.<String>read(TestAuth.body(changed), "$.changes[0].changedBy")).isEqualTo("admin");
        } finally {
            admin("PATCH", "/v1/admin/plans/free", "{\"aiTotal\": 10}");
        }
        assertThat(admin("PATCH", "/v1/admin/plans/gold", "{\"aiTotal\": 1}")).hasStatus(400);
        assertThat(admin("PATCH", "/v1/admin/plans/free", "{\"aiTotal\": 1.5}")).hasStatus(400);
        assertThat(admin("PATCH", "/v1/admin/plans/free", "{\"wishes\": 1}")).hasStatus(400);

        // an override with an end: effective until then, shown as expired afterwards
        var overridden = admin("PATCH", "/v1/admin/households/{id}/limits",
                "{\"recipes\": {\"value\": 200, \"until\": \"2099-03-31T22:00:00Z\"}, \"aiTotal\": {\"value\": null}}",
                household);
        assertThat(overridden).hasStatusOk();
        String body = TestAuth.body(overridden);
        assertThat(JsonPath.<List<Integer>>read(body, "$.limits[?(@.limit == 'recipes')].value")).containsExactly(200);
        assertThat(JsonPath.<List<String>>read(body, "$.limits[?(@.limit == 'recipes')].source")).containsExactly("override");
        assertThat(JsonPath.<List<Object>>read(body, "$.limits[?(@.limit == 'aiTotal')].value"))
                .containsExactly((Object) null);
        assertThat(JsonPath.<List<String>>read(body, "$.changes[*].limit")).containsExactlyInAnyOrder("recipes", "aiTotal");
        jdbc.sql("UPDATE household_limit SET valid_until = now() - interval '1 second' WHERE household_id = :h AND name = 'recipes'")
                .param("h", household).update();
        body = TestAuth.body(admin("GET", "/v1/admin/households/{id}/limits", null, household));
        assertThat(JsonPath.<List<Integer>>read(body, "$.limits[?(@.limit == 'recipes')].value")).containsExactly(25);
        assertThat(JsonPath.<List<String>>read(body, "$.limits[?(@.limit == 'recipes')].source")).containsExactly("plan");
        assertThat(JsonPath.<List<Integer>>read(body, "$.limits[?(@.limit == 'recipes')].override.value"))
                .containsExactly(200);
        assertThat(admin("PATCH", "/v1/admin/households/{id}/limits", "{\"recipes\": {\"value\": 1, \"until\": \"jutro\"}}",
                household)).hasStatus(400);
        assertThat(admin("GET", "/v1/admin/households/{id}/limits", null, UUID.randomUUID())).hasStatus(404);

        // the template: copied to new households only
        try {
            assertThat(admin("PATCH", "/v1/admin/limit-template", "{\"aiTotal\": {\"value\": 100, \"until\": null}}"))
                    .hasStatusOk();
            var created = admin("POST", "/v1/admin/households", "{\"name\": \"Szablon " + sfx + "\"}");
            assertThat(JsonPath.<Integer>read(TestAuth.body(created), "$.limits.aiTotal.value")).isEqualTo(100);
            assertThat(JsonPath.<Integer>read(TestAuth.body(admin("GET", "/v1/admin/households/{id}/limits", null,
                    household)), "$.limits[1].value")).isNull();
            String template = TestAuth.body(admin("GET", "/v1/admin/plans", null));
            assertThat(JsonPath.<Integer>read(template, "$.template.aiTotal.value")).isEqualTo(100);
            assertThat(JsonPath.<Integer>read(template, "$.template.recipes.value")).isEqualTo(40);
        } finally {
            admin("PATCH", "/v1/admin/limit-template", "{\"aiTotal\": null}");
        }
        assertThat(JsonPath.<java.util.Map<String, Object>>read(TestAuth.body(admin("GET", "/v1/admin/plans", null)),
                "$.template")).doesNotContainKey("aiTotal").containsKey("recipes");
    }

    @Test
    void flywayRefusesUnknownMigrations() {
        assertThat(flyway.getConfiguration().getIgnoreMigrationPatterns()).isEmpty();
    }
}
