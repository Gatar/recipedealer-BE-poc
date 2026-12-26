package com.gatar.recipedealer.dishimage;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestCaptures;
import com.gatar.recipedealer.llm.ClaudeClient;
import com.gatar.recipedealer.llm.LlmException;
import com.gatar.recipedealer.llm.LlmTestConfiguration;
import com.gatar.recipedealer.llm.StubClaudeClient;
import com.gatar.recipedealer.processing.JobWorker;
import com.jayway.jsonpath.JsonPath;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Default dish images: naming (Claude stub), the shared cache by dish key, FLUX (stub), catalog, limits, admin. */
@IntegrationTest
@TestPropertySource(properties = {"recipedealer.llm.api-key=test-key", "recipedealer.dish-images.enabled=true",
        "recipedealer.dish-images.api-key=test-bfl-key", "recipedealer.dish-images.delay=0s",
        "recipedealer.dish-images.max-usd-per-day=1000", "recipedealer.dish-images.max-usd-per-month=1000",
        "recipedealer.dish-images.new-keys-per-household-month=2"})
@Import({LlmTestConfiguration.class, DishImageTest.BflStub.class})
class DishImageTest {

    static final String HAIKU = "claude-haiku-5-5";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class BflStub {
        @Bean
        @Primary
        StubBflClient stubBflClient() {
            return new StubBflClient();
        }
    }

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JobWorker worker;

    @Autowired
    StubClaudeClient claude;

    @Autowired
    StubBflClient bfl;

    @Autowired
    DishImageService service;

    @Autowired
    DishCatalogImporter importer;

    String token;

    @BeforeEach
    void setUp() {
        token = TestAuth.enroll(mvc, "Dishes", "phone");
        worker.drain();
        claude.reset();
        bfl.reset();
        service.resume();
        // Tests share one database: recipes of other test classes are never named here.
        jdbc.sql("""
                INSERT INTO recipe_dish (recipe_id, title, dish_key, source)
                SELECT id, title, NULL, 'naming' FROM recipe WHERE title IS NOT NULL
                ON CONFLICT (recipe_id) DO UPDATE SET title = excluded.title, dish_key = recipe_dish.dish_key""").update();
        // enroll() always joins the default household: the new-key limit starts afresh for each test
        jdbc.sql("UPDATE dish_image SET requested_by_household = NULL").update();
    }

    /** Letters only: dish keys allow no digits. */
    private static String word() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            s.append((char) ('a' + ThreadLocalRandom.current().nextInt(26)));
        }
        return s.toString();
    }

    private UUID recipe(String token, String title, String image) {
        String url = "https://www.dishes-" + UUID.randomUUID() + ".pl/przepis/";
        return TestCaptures.newRecipe(mvc, token, worker, TestCaptures.webCapture(UUID.randomUUID(), c -> {
            c.withObject("source").put("url", url);
            c.withObject("raw").withObject("web").put("canonicalUrl", url);
            c.withObject("recipe").put("title", title);
            var images = c.withObject("recipe").putArray("images");
            if (image != null) {
                images.add(image);
            }
        }));
    }

    private static ClaudeClient.Response named(String key) {
        return StubClaudeClient.response(HAIKU, "end_turn",
                key == null ? "{\"dishKey\": null}" : "{\"dishKey\": \"" + key + "\"}", 1500, 0, 0, 10);
    }

    private static ClaudeClient.Response described(String text) {
        return StubClaudeClient.response(HAIKU, "end_turn", "{\"description\": \"" + text + "\"}", 200, 0, 0, 30);
    }

    private String thumbnail(UUID recipeId) {
        return jdbc.sql("SELECT thumbnail_blob FROM recipe WHERE id = :id").param("id", recipeId)
                .query(String.class).optional().orElse(null);
    }

    private String imageOf(String key) {
        return jdbc.sql("SELECT blob_sha256 FROM dish_image WHERE dish_key = :key").param("key", key)
                .query(String.class).optional().orElse(null);
    }

    private String view(String token, UUID recipeId) {
        return TestAuth.body(mvc.get().uri("/v1/recipes/{id}", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange());
    }

    private MvcTestResult admin(String method, String uri, Object... vars) {
        var request = method.equals("GET") ? mvc.get().uri(uri, vars) : mvc.post().uri(uri, vars);
        return request.header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
    }

    private void rename(String token, UUID recipeId, String title) {
        String lock = JsonPath.read(TestAuth.body(mvc.post().uri("/v1/recipes/{id}/lock", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange()), "$.lockId");
        String view = view(token, recipeId);
        ObjectNode recipe = (ObjectNode) JSON.readTree(view).get("recipe");
        recipe.put("title", title);
        assertThat(mvc.post().uri("/v1/recipes/{id}/revisions", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))
                .header("Lock-Id", lock)
                .header(HttpHeaders.IF_MATCH, "\"" + JsonPath.read(view, "$.headRevisionId") + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(recipe.toString())
                .exchange()).hasStatus2xxSuccessful();
    }

    @Test
    void aRecipeOfACatalogDishGetsTheCatalogSketchWithoutFlux() {
        UUID recipeId = recipe(token, "Pierogi ruskie mojej mamy " + word(), null);
        assertThat(thumbnail(recipeId)).isNull();
        claude.willAnswer(HAIKU, named("Pierogi Ruskie"));

        assertThat(service.drain().named()).isEqualTo(1);

        assertThat(thumbnail(recipeId)).isEqualTo(imageOf("pierogi ruskie")).isNotNull();
        assertThat(bfl.requests).isEmpty();
        String view = view(token, recipeId);
        assertThat(JsonPath.<String>read(view, "$.thumbnailKind")).isEqualTo("generated");
        // the naming prompt lists the catalog's keys; the household's title stays out of the shared tables
        ClaudeClient.Request request = claude.requests.getFirst();
        assertThat(request.systemPrompt()).contains("\npierogi ruskie\n", "\nzurek\n");
        assertThat(jdbc.sql("SELECT source FROM dish_image WHERE dish_key = 'pierogi ruskie'").query(String.class).single())
                .isEqualTo("catalog");
        // the blob is served to the household that shows it
        assertThat(mvc.get().uri("/v1/blobs/{sha}", thumbnail(recipeId))
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)))
                .hasStatusOk().hasContentType("image/webp");
    }

    @Test
    void aNewDishIsDescribedFromItsKeyGeneratedOnceAndSharedAcrossHouseholds() {
        String key = "dish " + word();
        UUID first = recipe(token, "Danie " + key, null);
        claude.willAnswer(HAIKU, named(key), described("A steaming bowl of golden soup with herbs, in a white bowl"));

        DishImageService.Round round = service.drain();

        assertThat(round.named()).isEqualTo(1);
        assertThat(round.generated()).isEqualTo(1);
        assertThat(bfl.requests).hasSize(1);
        assertThat(bfl.requests.getFirst().prompt()).contains(key + " (A steaming bowl of golden soup")
                .doesNotContain("Danie");
        assertThat(claude.requests.get(1).parts()).containsExactly(new ClaudeClient.Text(key));
        String sketch = imageOf(key);
        assertThat(thumbnail(first)).isEqualTo(sketch).isNotNull();
        Map<String, Object> cost = jdbc.sql("""
                        SELECT sum(cost_usd) FILTER (WHERE kind = 'generate') AS image, count(*) AS calls
                        FROM dish_image_cost WHERE dish_key = :key""").param("key", key).query().singleRow();
        assertThat(cost.get("image").toString()).isEqualTo("0.015000");
        assertThat(cost.get("calls")).isEqualTo(2L);

        // another household, the same dish: naming only, the image is reused
        String other = JsonPath.read(TestAuth.found(mvc, TestAuth.testEmail("dish-" + word()), "Other"), "$.token");
        UUID second = recipe(other, "Zupa " + word(), null);
        claude.willAnswer(HAIKU, named(key));
        assertThat(service.drain().generated()).isZero();
        assertThat(bfl.requests).hasSize(1);
        assertThat(thumbnail(second)).isEqualTo(sketch);
        assertThat(mvc.get().uri("/v1/blobs/{sha}", sketch)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(other)).exchange()).hasStatusOk();
        // the household budget is untouched (system cost)
        assertThat(jdbc.sql("SELECT count(*) FROM dish_naming WHERE recipe_id IN (:ids)")
                .param("ids", List.of(first, second)).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void aRecipeWithAMainPhotoOrACapturePhotoIsNeverNamed() {
        recipe(token, "Ze zdjęciem " + word(), "https://www.example.invalid/photo-" + UUID.randomUUID() + ".jpg");
        assertThat(service.drain().named()).isZero();
        assertThat(claude.requests).isEmpty();
    }

    @Test
    void aRenamedRecipeIsNamedAgainAndNotFoodHasNoSketch() {
        UUID recipeId = recipe(token, "Żurek " + word(), null);
        claude.willAnswer(HAIKU, named("zurek"));
        service.drain();
        assertThat(thumbnail(recipeId)).isEqualTo(imageOf("zurek"));

        rename(token, recipeId, "Mieszanka przypraw " + word());
        claude.willAnswer(HAIKU, named(null));
        assertThat(service.drain().named()).isEqualTo(1);
        assertThat(thumbnail(recipeId)).isNull();
        assertThat(view(token, recipeId)).doesNotContain("thumbnailKind");
        // nothing to do until the title changes again
        assertThat(service.drain().named()).isZero();
    }

    @Test
    void anInvalidAnswerIsRecordedAndRetriedAtMostThreeTimes() {
        UUID recipeId = recipe(token, "Coś " + word(), null);
        claude.willAnswer(HAIKU, StubClaudeClient.response(HAIKU, "end_turn", "{\"dishKey\": \"a1\"}", 100, 0, 0, 5));
        assertThat(service.drain().named()).isZero();
        assertThat(jdbc.sql("SELECT status FROM dish_naming WHERE recipe_id = :id").param("id", recipeId)
                .query(String.class).single()).isEqualTo("failed");
        // the next round waits an hour
        assertThat(service.drain().named()).isZero();
    }

    @Test
    void aNewKeyLimitPerHouseholdStopsGeneration() {
        for (int i = 0; i < 3; i++) {
            recipe(token, "Nowe " + word(), null);
            claude.willAnswer(HAIKU, named("limited " + word()));
        }
        claude.willAnswer(HAIKU, described("A plate of food, on a white plate, simple and plain"),
                described("A plate of food, on a white plate, simple and plain"));
        service.drain();
        assertThat(bfl.requests).hasSize(2);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM recipe_dish rd LEFT JOIN dish_image di ON di.dish_key = rd.dish_key
                        WHERE di.dish_key IS NULL AND rd.dish_key LIKE 'limited %'""").query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    void anAccountErrorPausesGenerationUntilResumed() {
        String key = "paused " + word();
        UUID recipeId = recipe(token, "Pauza " + word(), null);
        claude.willAnswer(HAIKU, named(key), described("A bowl of noodles with broth and green onions, in a bowl"));
        bfl.willFail(new BflClient.BflException(BflClient.BflException.Kind.UNAVAILABLE, "BFL answered 402", null));

        assertThat(service.drain().generated()).isZero();
        assertThat(service.paused()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM admin_alarm WHERE kind = 'dish_images_paused' AND resolved_at IS NULL")
                .query(Long.class).single()).isPositive();
        assertThat(service.drain().generated()).isZero();
        assertThat(bfl.requests).hasSize(1);

        assertThat(admin("POST", "/v1/admin/dish-images/resume")).hasStatus(204);
        assertThat(service.drain().generated()).isEqualTo(1);
        assertThat(thumbnail(recipeId)).isEqualTo(imageOf(key)).isNotNull();
    }

    @Test
    void aTransientErrorIsRetriedLater() {
        String key = "retried " + word();
        recipe(token, "Ponów " + word(), null);
        claude.willAnswer(HAIKU, named(key), described("A slice of cake with cream, on a small plate, with a fork"));
        bfl.willFail(new BflClient.BflException(BflClient.BflException.Kind.TRANSIENT, "BFL answered 503", null));
        service.drain();
        Map<String, Object> row = jdbc.sql("SELECT status, attempts, next_attempt_at > now() AS later FROM dish_image WHERE dish_key = :key")
                .param("key", key).query().singleRow();
        assertThat(row).containsEntry("status", "pending").containsEntry("attempts", 1).containsEntry("later", true);
        // the description is kept: the retry does not call Claude again
        jdbc.sql("UPDATE dish_image SET next_attempt_at = now() WHERE dish_key = :key").param("key", key).update();
        assertThat(service.drain().generated()).isEqualTo(1);
        assertThat(claude.requests).hasSize(2);
    }

    @Test
    void theFuseStopsNamingAndGeneration() {
        recipe(token, "Bezpiecznik " + word(), null);
        UUID costId = UUID.randomUUID();
        jdbc.sql("INSERT INTO dish_image_cost (id, dish_key, kind, status, cost_usd) VALUES (:id, 'fuse test', 'generate', 'succeeded', 5000)")
                .param("id", costId).update();
        try {
            assertThat(service.drain().named()).isZero();
            assertThat(claude.requests).isEmpty();
        } finally {
            jdbc.sql("DELETE FROM dish_image_cost WHERE id = :id").param("id", costId).update();
        }
    }

    @Test
    void adminRegeneratesAndBlocksAKey() {
        String key = "admin " + word();
        UUID recipeId = recipe(token, "Admin " + word(), null);
        claude.willAnswer(HAIKU, named(key), described("A pile of golden fries in a paper cone, with ketchup"));
        service.drain();
        String first = imageOf(key);

        assertThat(admin("POST", "/v1/admin/dish-images/{key}/regenerate", key)).hasStatus(202);
        // the old image stays shown meanwhile
        assertThat(thumbnail(recipeId)).isEqualTo(first);
        assertThat(service.drain().generated()).isEqualTo(1);
        String second = imageOf(key);
        assertThat(second).isNotEqualTo(first);
        assertThat(thumbnail(recipeId)).isEqualTo(second);
        assertThat(bfl.requests.get(1).seed()).isNotEqualTo(bfl.requests.get(0).seed());
        assertThat(jdbc.sql("SELECT count(*) FROM blob WHERE sha256 = :sha").param("sha", first).query(Long.class).single())
                .isZero();

        assertThat(admin("POST", "/v1/admin/dish-images/{key}/block", key)).hasStatus(204);
        assertThat(thumbnail(recipeId)).isNull();
        assertThat(imageOf(key)).isNull();
        assertThat(admin("POST", "/v1/admin/dish-images/{key}/block", "no such key")).hasStatus(404);

        String list = TestAuth.body(admin("GET", "/v1/admin/dish-images?status=blocked"));
        assertThat(JsonPath.<List<String>>read(list, "$.images[*].dishKey")).contains(key);
        assertThat(JsonPath.<Boolean>read(list, "$.state.active")).isTrue();
    }

    @Autowired
    com.gatar.recipedealer.TestMail mail;

    private MvcTestResult report(String token, UUID recipeId, String body) {
        var request = mvc.post().uri("/v1/recipes/{id}/dish-image/report", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token));
        return (body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(body)).exchange();
    }

    @Test
    void aReportedSketchIsMailedListedFirstAndResolvedByTheAdmin() {
        String key = "reported " + word();
        UUID recipeId = recipe(token, "Zgłoszone " + word(), null);
        claude.willAnswer(HAIKU, named(key), described("A plate of dumplings with fried onion on a wooden table"));
        service.drain();
        String sketch = imageOf(key);
        assertThat(thumbnail(recipeId)).isEqualTo(sketch).isNotNull();
        int mails = mail.to("contact@recipedealer.com").size();

        assertThat(report(token, recipeId, "{\"comment\": \"  To nie są pierogi  \"}")).hasStatus(202);
        var sent = mail.await("contact@recipedealer.com", mails + 1);
        assertThat(sent.subject()).contains(key);
        assertThat(sent.text()).contains("To nie są pierogi");
        // the same device again: nothing new, no second mail
        assertThat(report(token, recipeId, null)).hasStatus(202);
        assertThat(jdbc.sql("SELECT count(*) FROM dish_image_report WHERE dish_key = :key").param("key", key)
                .query(Long.class).single()).isEqualTo(1);
        // the image itself is untouched
        assertThat(thumbnail(recipeId)).isEqualTo(sketch);

        String list = TestAuth.body(admin("GET", "/v1/admin/dish-images"));
        assertThat(JsonPath.<String>read(list, "$.images[0].dishKey")).isEqualTo(key);
        assertThat(JsonPath.<String>read(list, "$.images[0].reports[0].comment")).isEqualTo("To nie są pierogi");
        assertThat(JsonPath.<Boolean>read(list, "$.images[0].reports[0].currentImage")).isTrue();
        assertThat(JsonPath.<Integer>read(list, "$.reportedKeys")).isGreaterThanOrEqualTo(1);
        assertThat(JsonPath.<List<String>>read(TestAuth.body(admin("GET", "/v1/admin/dish-images?status=reported")),
                "$.images[*].dishKey")).contains(key).doesNotContain("apple pie");

        assertThat(admin("POST", "/v1/admin/dish-images/{key}/resolve-reports", key)).hasStatus(204);
        assertThat(admin("POST", "/v1/admin/dish-images/{key}/resolve-reports", key)).hasStatus(404);
        assertThat(JsonPath.<List<String>>read(TestAuth.body(admin("GET", "/v1/admin/dish-images?status=reported")),
                "$.images[*].dishKey")).doesNotContain(key);
        // resolved: the device may report the sketch again
        assertThat(report(token, recipeId, null)).hasStatus(202);
        // blocking resolves the open reports
        assertThat(admin("POST", "/v1/admin/dish-images/{key}/block", key)).hasStatus(204);
        assertThat(jdbc.sql("SELECT count(*) FROM dish_image_report WHERE dish_key = :key AND resolved_at IS NULL")
                .param("key", key).query(Long.class).single()).isZero();
        // no sketch any more
        assertThat(report(token, recipeId, null)).hasStatus(409);
        assertThat(TestAuth.body(report(token, recipeId, null))).contains("no_dish_image");
    }

    @Test
    void reportsAreLimitedAndScopedToTheHousehold() {
        String key = "limited " + word();
        UUID recipeId = recipe(token, "Limit " + word(), null);
        claude.willAnswer(HAIKU, named(key), described("A bowl of tomato soup with cream and basil leaves"));
        service.drain();

        String other = JsonPath.read(TestAuth.found(mvc, TestAuth.testEmail("report-" + word()), "Other"), "$.token");
        assertThat(report(other, recipeId, null)).hasStatus(404);
        assertThat(report(token, recipeId, "{\"comment\": \"" + "x".repeat(501) + "\"}")).hasStatus(400);
        UUID photo = recipe(token, "Ze zdjęciem " + word(), "https://www.example.com/photo-" + word() + ".jpg");
        assertThat(report(token, photo, null)).hasStatus(409);

        assertThat(report(token, recipeId, null)).hasStatus(202);
        // four more reports of this device today (resolved), then the open one resolved: the fifth is the limit
        jdbc.sql("""
                INSERT INTO dish_image_report (id, dish_key, household_id, device_id, created_at, resolved_at)
                SELECT gen_random_uuid(), dish_key, household_id, device_id, now(), now()
                FROM dish_image_report, generate_series(1, 4) WHERE dish_key = :key""").param("key", key).update();
        jdbc.sql("UPDATE dish_image_report SET resolved_at = now() WHERE dish_key = :key").param("key", key).update();
        assertThat(report(token, recipeId, null)).hasStatus(429);
        assertThat(TestAuth.body(report(token, recipeId, null))).contains("too_many_reports");
    }

    @Test
    void sampleRecipesGetTheirFixedKeyWithoutClaude() {
        UUID recipeId = recipe(token, "Szybka szarlotka", null);
        jdbc.sql("UPDATE recipe SET sample_pack = 'starter-1' WHERE id = :id").param("id", recipeId).update();
        jdbc.sql("DELETE FROM recipe_dish WHERE recipe_id = :id").param("id", recipeId).update();

        assertThat(service.drain().samples()).isEqualTo(1);
        assertThat(claude.requests).isEmpty();
        assertThat(thumbnail(recipeId)).isEqualTo(imageOf("apple pie")).isNotNull();
    }

    /** The app syncs right after the login: the first feed already has the sketches, before any round ran. */
    @ParameterizedTest
    @ValueSource(strings = {"pl", "en"})
    void aNewHouseholdsFirstSyncHasTheSampleSketches(String language) {
        var founded = TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ania", "language": "%s", "deviceName": "Pixel"}"""
                .formatted(TestAuth.ticket(mvc, TestAuth.testEmail("sketches-" + UUID.randomUUID())), language));
        assertThat(founded).hasStatus(201);
        String session = TestAuth.body(founded);

        String feed = TestAuth.body(mvc.get().uri("/v1/recipes").header(HttpHeaders.AUTHORIZATION,
                TestAuth.bearer(JsonPath.read(session, "$.token"))).exchange());

        List<String> recipes = JsonPath.read(feed, "$.items[*].recipeId");
        List<String> blobs = JsonPath.read(feed, "$.items[*].thumbnailBlob");
        List<String> kinds = JsonPath.read(feed, "$.items[*].thumbnailKind");
        assertThat(recipes).isNotEmpty();
        assertThat(blobs).hasSameSizeAs(recipes).doesNotContainNull();
        assertThat(kinds).hasSameSizeAs(recipes).containsOnly("generated");
        assertThat(claude.requests).isEmpty();
    }

    @Test
    void catalogImportIsIdempotentAndLeavesReadyKeysAlone() {
        assertThat(importer.importCatalog()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM dish_image WHERE source = 'catalog' AND status = 'ready'")
                .query(Long.class).single()).isGreaterThanOrEqualTo(26);
    }

    @Test
    void recipePurgeRemovesItsDishRows() {
        UUID recipeId = recipe(token, "Do usunięcia " + word(), null);
        claude.willAnswer(HAIKU, named("zurek"));
        service.drain();
        String lock = JsonPath.read(TestAuth.body(mvc.post().uri("/v1/recipes/{id}/lock", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange()), "$.lockId");
        assertThat(mvc.delete().uri("/v1/recipes/{id}", recipeId).header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))
                .header("Lock-Id", lock)).hasStatus(204);
        assertThat(purge.purgeRecipe(recipeId)).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM recipe_dish WHERE recipe_id = :id").param("id", recipeId)
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM dish_naming WHERE recipe_id = :id").param("id", recipeId)
                .query(Long.class).single()).isZero();
        assertThat(imageOf("zurek")).isNotNull();
    }

    @Autowired
    com.gatar.recipedealer.purge.PurgeService purge;

    @Test
    void theDescriptionMustBeSafe() {
        assertThat(DishPrompts.cleanDescription("Golden pierogi 12 pcs, with onions — on a plate"))
                .isEqualTo("Golden pierogi pcs, with onions on a plate");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DishPrompts.cleanDescription("see https://x.com"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(DishPrompts.normalizeKey("  Żurek  Staropolski! ")).isEqualTo("zurek staropolski");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DishPrompts.normalizeKey("one two three four five six seven"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(HttpBflClient.isBflHost("https://api.eu9.bfl.ai/v1/get_result?id=1")).isTrue();
        assertThat(HttpBflClient.isBflHost("https://evil.com/?bfl.ai")).isFalse();
        assertThat(HttpBflClient.isBflHost("http://api.bfl.ai/")).isFalse();
        assertThat(HttpBflClient.isBflHost("https://bfl.ai.evil.com/")).isFalse();
    }

    @Test
    void unavailableClaudeLeavesTheRecipeForLater() {
        recipe(token, "Bez klucza " + word(), null);
        claude.willAnswer(HAIKU, StubClaudeClient.error(LlmException.Kind.UNAVAILABLE, "authentication_error", 401));
        assertThat(service.drain().named()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM dish_naming WHERE created_at > now() - interval '1 minute' AND error_type = 'authentication_error'")
                .query(Long.class).single()).isZero();
    }
}
