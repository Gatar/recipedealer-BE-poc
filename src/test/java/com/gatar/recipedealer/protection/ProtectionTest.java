package com.gatar.recipedealer.protection;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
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
import com.gatar.recipedealer.auth.LoginRateLimiter;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.llm.LlmException;
import com.gatar.recipedealer.llm.LlmTestConfiguration;
import com.gatar.recipedealer.llm.StubClaudeClient;
import com.gatar.recipedealer.photo.OriginalsCleanup;
import com.gatar.recipedealer.photo.OriginalsCleanup.Mode;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.processing.JobWorker;
import com.jayway.jsonpath.JsonPath;

import tools.jackson.databind.node.ObjectNode;

/**
 * Stage 2 of the account rework (protection and storage): upload limits (JSON size, pages, captures per day), the
 * limit of tries again, recipe size limits, the login limiter per key and address, and the removal of originals.
 */
@IntegrationTest
@TestPropertySource(properties = {"recipedealer.llm.api-key=test-key", "recipedealer.captures.max-body-bytes=60000"})
@Import(LlmTestConfiguration.class)
class ProtectionTest {

    static final String HAIKU = "claude-haiku-5-5";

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
    LoginRateLimiter rateLimiter;

    @Autowired
    OriginalsCleanup originals;

    @Autowired
    BlobStore blobs;

    String sfx;
    UUID household;
    String token;

    @BeforeEach
    void setUp() {
        worker.drain();
        claude.reset();
        rateLimiter.reset();
        sfx = UUID.randomUUID().toString().substring(0, 8);
        household = TestLimits.household(jdbc, "Ochrona " + sfx);
        token = tokens.enroll(household, "Ochrona-" + sfx, "phone").token();
    }

    private ObjectNode capture(String slug) {
        return TestCaptures.webCapture(UUID.randomUUID(), "https://ochrona-" + sfx + ".pl/" + slug, "Placek " + slug + " " + sfx);
    }

    private static String error(MvcTestResult result) {
        return JsonPath.read(TestAuth.body(result), "$.error");
    }

    private static byte[] pdf(int pages) throws IOException {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) {
                document.addPage(new PDPage());
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] jpeg() throws IOException {
        BufferedImage image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(java.util.concurrent.ThreadLocalRandom.current().nextInt(0xFFFFFF)));
        g.fillRect(0, 0, 640, 480);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    private MvcTestResult putWithPdf(ObjectNode capture, byte[] pdf) {
        capture.withArray("attachments").add(TestCaptures.attachment("doc.pdf", "pdf", "application/pdf"));
        return TestCaptures.put(mvc, token, UUID.fromString(capture.get("captureId").asString()),
                TestCaptures.capturePart(TestCaptures.bytes(capture)),
                TestCaptures.filePart("doc.pdf", "application/pdf", pdf));
    }

    @Test
    void aCaptureOfMoreThanTenPagesIsRefused() throws IOException {
        assertThat(putWithPdf(capture("dziesiec"), pdf(10))).hasStatus(201);

        MvcTestResult eleven = putWithPdf(capture("jedenascie"), pdf(11));
        assertThat(eleven).hasStatus(400);
        assertThat(error(eleven)).isEqualTo("too_many_pages");
        assertThat(TestAuth.body(eleven)).contains("11 pages").contains("at most 10");

        // a PDF of 9 pages and 2 photos are 11 pages too
        ObjectNode mixed = capture("mieszane");
        mixed.withArray("attachments").add(TestCaptures.attachment("a.jpg", "image", "image/jpeg"))
                .add(TestCaptures.attachment("b.png", "screenshot", "image/png"))
                .add(TestCaptures.attachment("doc.pdf", "pdf", "application/pdf"));
        MvcTestResult result = TestCaptures.put(mvc, token, UUID.fromString(mixed.get("captureId").asString()),
                TestCaptures.capturePart(TestCaptures.bytes(mixed)), TestCaptures.filePart("a.jpg", "image/jpeg", jpeg()),
                TestCaptures.filePart("b.png", "image/png", jpeg()), TestCaptures.filePart("doc.pdf", "application/pdf", pdf(9)));
        assertThat(result).hasStatus(400);
        assertThat(error(result)).isEqualTo("too_many_pages");
    }

    @Test
    void aTooLargeCaptureIsRefused() {
        ObjectNode big = capture("duzy");
        big.withObject("raw").put("text", "x".repeat(70_000));
        MvcTestResult result = TestCaptures.put(mvc, token, UUID.fromString(big.get("captureId").asString()),
                TestCaptures.capturePart(TestCaptures.bytes(big)));
        assertThat(result).hasStatus(413);
        assertThat(error(result)).isEqualTo("capture_too_large");
    }

    @Test
    void capturesPerDayAreLimitedButAStoredCaptureCanBeSentAgain() {
        TestLimits.set(jdbc, household, Limit.CAPTURES_PER_DAY, 2);
        ObjectNode first = capture("pierwszy");
        TestCaptures.upload(mvc, token, first);
        TestCaptures.upload(mvc, token, capture("drugi"));

        ObjectNode thirdCapture = capture("trzeci");
        MvcTestResult third = TestCaptures.put(mvc, token, UUID.fromString(thirdCapture.get("captureId").asString()),
                TestCaptures.capturePart(TestCaptures.bytes(thirdCapture)));
        assertThat(third).hasStatus(429);
        assertThat(error(third)).isEqualTo("too_many_captures");

        assertThat(TestCaptures.put(mvc, token, UUID.fromString(first.get("captureId").asString()),
                TestCaptures.capturePart(TestCaptures.bytes(first)))).hasStatus(200);

        // the plan's limit (100) applies again once the override goes
        TestLimits.unset(jdbc, household, Limit.CAPTURES_PER_DAY);
        TestCaptures.upload(mvc, token, thirdCapture);
    }

    private MvcTestResult retry(UUID captureId) {
        return mvc.post().uri("/v1/captures/{id}/llm-extraction", captureId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange();
    }

    @Test
    void onlyAFailedReadingCanBeTriedAgainAndAtMostTwice() {
        ObjectNode readable = capture("gotowy");
        UUID done = TestCaptures.upload(mvc, token, readable);
        worker.drain();
        assertThat(error(retry(done))).isEqualTo("not_retryable");

        ObjectNode needsAi = capture("ai");
        needsAi.withObject("recipe").putArray("stepGroups");
        needsAi.withObject("recipe").putArray("ingredientGroups");
        UUID failed = TestCaptures.upload(mvc, token, needsAi);
        for (int i = 0; i < 3; i++) {
            claude.willAnswer(HAIKU, StubClaudeClient.error(LlmException.Kind.UNAVAILABLE, "authentication_error", 401));
        }
        worker.drain();
        assertThat(JsonPath.<String>read(TestAuth.body(TestCaptures.status(mvc, token, failed)), "$.reason"))
                .isEqualTo("LLM_UNAVAILABLE");

        assertThat(retry(failed)).hasStatus(202);
        worker.drain();
        assertThat(retry(failed)).hasStatus(202);
        worker.drain();
        MvcTestResult third = retry(failed);
        assertThat(third).hasStatus(409);
        assertThat(error(third)).isEqualTo("retry_limit_reached");
        assertThat(claude.requests).hasSize(3);

        // the admin may still reprocess it
        assertThat(mvc.post().uri("/v1/admin/llm-extractions").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"captureIds\": [\"" + failed + "\"]}").exchange())
                .bodyJson().extractingPath("$.queued[0]").isEqualTo(failed.toString());
        claude.willAnswer(HAIKU, StubClaudeClient.error(LlmException.Kind.UNAVAILABLE, "authentication_error", 401));
        worker.drain();
    }

    /** Saves with the edit lock (taken once: a refused save keeps it) and the current head. */
    private MvcTestResult save(UUID recipeId, String body) {
        String recipe = TestAuth.body(mvc.get().uri("/v1/recipes/{id}", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange());
        String head = JsonPath.read(recipe, "$.headRevisionId");
        if (lock == null) {
            lock = JsonPath.read(TestAuth.body(mvc.post().uri("/v1/recipes/{id}/lock", recipeId)
                    .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange()), "$.lockId");
        }
        return mvc.post().uri("/v1/recipes/{id}/revisions", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).header("Lock-Id", lock)
                .header(HttpHeaders.IF_MATCH, "\"" + head + "\"")
                .contentType(MediaType.APPLICATION_JSON).content(body).exchange();
    }

    String lock;

    @Test
    void aSavedRecipeHasSizeLimitsAndOnePhoto() {
        UUID recipeId = TestCaptures.newRecipe(mvc, token, worker, capture("edycja"));
        String steps = "{\"items\": [\"Upiec.\"]}";
        String ingredients = "{\"items\": [\"mąka\"]}";

        MvcTestResult longTitle = save(recipeId, """
                {"title": "%s", "ingredientGroups": [%s], "stepGroups": [%s]}""".formatted("T".repeat(201), ingredients, steps));
        assertThat(longTitle).hasStatus(400);
        assertThat(error(longTitle)).isEqualTo("recipe_too_large");

        String many = "{\"items\": [" + "\"krok\",".repeat(100) + "\"krok\"]}";
        MvcTestResult tooManySteps = save(recipeId, """
                {"title": "Placek", "ingredientGroups": [%s], "stepGroups": [%s]}""".formatted(ingredients, many));
        assertThat(error(tooManySteps)).isEqualTo("recipe_too_large");

        MvcTestResult bigText = save(recipeId, """
                {"title": "Placek", "ingredientGroups": [%s], "stepGroups": [%s], "notes": ["%s"]}"""
                .formatted(ingredients, steps, "n".repeat(66_000)));
        assertThat(error(bigText)).isEqualTo("recipe_too_large");

        MvcTestResult twoPhotos = save(recipeId, """
                {"title": "Placek %s", "ingredientGroups": [%s], "stepGroups": [%s],
                 "images": ["https://ochrona-%s.pl/a.jpg", "https://ochrona-%s.pl/b.jpg"]}"""
                .formatted(sfx, ingredients, steps, sfx, sfx));
        assertThat(twoPhotos).hasStatus(201);
        assertThat(JsonPath.<java.util.List<String>>read(TestAuth.body(twoPhotos), "$.recipe.images"))
                .containsExactly("https://ochrona-" + sfx + ".pl/a.jpg");
    }

    private MvcTestResult login(String userName, String address) {
        return mvc.post().uri("/v1/auth/login").header("X-Forwarded-For", address)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userName\": \"%s\", \"password\": \"zle\", \"deviceName\": \"Pixel\"}".formatted(userName))
                .exchange();
    }

    @Test
    void failedLoginsAreLimitedPerAccountAndPerAddressWithoutAGlobalLock() {
        String attacker = "203.0.113.7";
        for (int i = 0; i < 20; i++) {
            assertThat(login("ktos-" + i + "-" + sfx, attacker)).hasStatus(401);
        }
        assertThat(login("ktos-nowy-" + sfx, attacker)).hasStatus(429);
        // another address is not blocked by that
        assertThat(login("ktos-nowy-" + sfx, "198.51.100.4")).hasStatus(401);

        // one account: 5 attempts from any address
        for (int i = 0; i < 5; i++) {
            assertThat(login("konto-" + sfx, "198.51.100." + (10 + i))).hasStatus(401);
        }
        assertThat(login("konto-" + sfx, "198.51.100.99")).hasStatus(429);

        // shared invitation codes: wrong codes from one address do not block joining from another
        String join = "{\"invitationCode\": \"AAAA-AAAA\", \"userName\": \"Nowy-%s\", \"password\": \"x\", \"deviceName\": \"P\"}";
        for (int i = 0; i < 5; i++) {
            mvc.post().uri("/v1/auth/join").header("X-Forwarded-For", "192.0.2.1").contentType(MediaType.APPLICATION_JSON)
                    .content(join.formatted(sfx)).exchange();
        }
        assertThat(mvc.post().uri("/v1/auth/join").header("X-Forwarded-For", "192.0.2.1").contentType(MediaType.APPLICATION_JSON)
                .content(join.formatted(sfx)).exchange()).hasStatus(429);
        assertThat(mvc.post().uri("/v1/auth/join").header("X-Forwarded-For", "192.0.2.2").contentType(MediaType.APPLICATION_JSON)
                .content(join.formatted(sfx)).exchange()).hasStatus(403);
    }

    private UUID decidedPhotoCapture(UUID householdId, String deviceToken, String slug) throws IOException {
        ObjectNode capture = TestCaptures.webCapture(UUID.randomUUID(), "https://ochrona-" + sfx + ".pl/" + slug,
                "Zdjęcie " + slug + " " + sfx);
        capture.withObject("recipe").remove("images");
        capture.withArray("attachments").add(TestCaptures.attachment("photo.jpg", "image", "image/jpeg"));
        UUID id = UUID.fromString(capture.get("captureId").asString());
        assertThat(TestCaptures.put(mvc, deviceToken, id, TestCaptures.capturePart(TestCaptures.bytes(capture)),
                TestCaptures.filePart("photo.jpg", "image/jpeg", jpeg()))).hasStatus(201);
        worker.drain();
        assertThat(TestCaptures.resolve(mvc, deviceToken, id, "{\"action\":\"NEW\"}")).hasStatusOk();
        return id;
    }

    private void decidedDaysAgo(UUID captureId, int days) {
        jdbc.sql("UPDATE capture_state SET updated_at = now() - make_interval(days => :d) WHERE capture_id = :id")
                .param("d", days).param("id", captureId).update();
        jdbc.sql("UPDATE capture_resolution SET applied_at = now() - make_interval(days => :d) WHERE capture_id = :id")
                .param("d", days).param("id", captureId).update();
    }

    private String thumbnail(UUID captureId) {
        return jdbc.sql("""
                        SELECT r.thumbnail_blob FROM recipe r JOIN capture_resolution c ON c.applied_recipe_id = r.id
                        WHERE c.capture_id = :id""").param("id", captureId).query(String.class).single();
    }

    private int attachments(UUID captureId) {
        return jdbc.sql("SELECT count(*) FROM capture_attachment WHERE capture_id = :id").param("id", captureId)
                .query(Integer.class).single();
    }

    @Test
    void originalsGoSevenDaysAfterTheDecisionAndTheThumbnailStays() throws IOException {
        UUID old = decidedPhotoCapture(household, token, "stare");
        UUID recent = decidedPhotoCapture(household, token, "nowe");
        String defaultToken = tokens.enroll(Households.DEFAULT_ID, "Domowy-" + sfx, "phone").token();
        UUID ours = decidedPhotoCapture(Households.DEFAULT_ID, defaultToken, "nasze");
        decidedDaysAgo(old, 8);
        decidedDaysAgo(recent, 6);
        decidedDaysAgo(ours, 30);
        String original = thumbnail(old);
        assertThat(original).isNotNull();

        var preview = originals.sweep(Mode.DRY_RUN);
        assertThat(preview).anySatisfy(r -> assertThat(r.captureId()).isEqualTo(old));
        assertThat(preview).noneSatisfy(r -> assertThat(r.captureId()).isIn(recent, ours));
        assertThat(attachments(old)).isEqualTo(1);

        var removed = originals.sweep(Mode.DELETE);
        assertThat(removed).anySatisfy(r -> {
            assertThat(r.captureId()).isEqualTo(old);
            assertThat(r.removed()).isTrue();
        });
        assertThat(attachments(old)).isZero();
        assertThat(attachments(recent)).isEqualTo(1);
        assertThat(attachments(ours)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM attachment_removal WHERE capture_id = :id").param("id", old)
                .query(Integer.class).single()).isEqualTo(1);

        String kept = thumbnail(old);
        assertThat(kept).isNotNull().isNotEqualTo(original);
        assertThat(blobs.exists(kept)).isTrue();
        assertThat(blobs.exists(original)).isFalse();
        assertThat(JsonPath.<String>read(TestAuth.body(TestCaptures.status(mvc, token, old)), "$.status")).isEqualTo("done");
    }
}
