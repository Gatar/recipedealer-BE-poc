package com.gatar.recipedealer.household;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestCaptures;
import com.gatar.recipedealer.TestMail;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.processing.JobWorker;
import com.gatar.recipedealer.purge.HouseholdSources;
import com.gatar.recipedealer.purge.PurgeService;
import tools.jackson.databind.node.ObjectNode;

/** Stage 8 (docs/accounts-simplification.md §8): the restore period, the website's deletion link, admin actions. */
@IntegrationTest
class HouseholdDeletionTest {

    private static final Pattern LINK = Pattern.compile("/delete#([A-Za-z0-9_-]{43})");

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JobWorker worker;

    @Autowired
    PurgeService purge;

    @Autowired
    HouseholdSources sources;

    @Autowired
    BlobStore blobs;

    @Autowired
    TestMail mail;

    String sfx;
    String email;
    String owner;
    UUID household;

    @BeforeEach
    void setUp() {
        sfx = UUID.randomUUID().toString().substring(0, 8);
        email = TestAuth.testEmail("deleted-" + sfx);
        String founded = TestAuth.found(mvc, email, "Ewa");
        owner = TestAuth.read(founded, "$.token");
        household = UUID.fromString(TestAuth.read(founded, "$.me.household.householdId"));
        worker.drain();
    }

    private MvcTestResult send(HttpMethod method, String uri, String token, String json) {
        return TestAuth.send(mvc, method, uri, token, json);
    }

    private MvcTestResult post(String uri, String token, String json) {
        var request = mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(json);
        if (token != null) {
            request = request.header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token));
        }
        return request.exchange();
    }

    private long count(String sql, Object id) {
        return jdbc.sql(sql).param("id", id).query(Long.class).single();
    }

    /** A recipe from a decided capture with a photo attachment (its thumbnail); returns {recipe, capture, photo blob}. */
    private Object[] photoRecipe(String token) throws IOException {
        ObjectNode capture = TestCaptures.webCapture(UUID.randomUUID(), "https://usuwanie-" + sfx + ".pl/" + UUID.randomUUID(),
                "Placek " + sfx);
        capture.withObject("recipe").remove("images");
        capture.withArray("attachments").add(TestCaptures.attachment("photo.jpg", "image", "image/jpeg"));
        UUID id = UUID.fromString(capture.get("captureId").asString());
        assertThat(TestCaptures.put(mvc, token, id, TestCaptures.capturePart(TestCaptures.bytes(capture)),
                TestCaptures.filePart("photo.jpg", "image/jpeg", jpeg()))).hasStatus(201);
        worker.drain();
        String body = TestAuth.body(TestCaptures.resolve(mvc, token, id, "{\"action\":\"NEW\"}"));
        String photo = jdbc.sql("SELECT blob_sha256 FROM capture_attachment WHERE capture_id = :id").param("id", id)
                .query(String.class).single();
        return new Object[] {UUID.fromString(TestAuth.read(body, "$.recipes[0].recipeId")), id, photo};
    }

    /** A capture that never became a recipe: uploaded, its job still queued. */
    private UUID pendingCapture(String token) {
        return TestCaptures.upload(mvc, token, TestCaptures.webCapture(UUID.randomUUID(),
                "https://usuwanie-" + sfx + ".pl/czeka-" + UUID.randomUUID(), "Czeka " + sfx));
    }

    private void periodOver() {
        jdbc.sql("UPDATE household SET purge_after = now() - interval '1 minute' WHERE id = :id")
                .param("id", household).update();
    }

    @Test
    void aDeletedHouseholdLosesItsSourcesAtOnceAndWaitsForItsOwner() throws IOException {
        String member = TestAuth.read(TestAuth.pair(mvc, TestAuth.pairingCode(mvc, owner), "Kuba", "Tablet"), "$.token");
        Object[] recipe = photoRecipe(owner);
        UUID pending = pendingCapture(member);

        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);

        // paused, not revoked: every call says when the household can still be restored
        for (String token : new String[] {owner, member}) {
            var paused = send(HttpMethod.GET, "/v1/me", token, null);
            assertThat(paused).hasStatus(403);
            assertThat(TestAuth.<String>read(TestAuth.body(paused), "$.error")).isEqualTo("household_deleted");
            assertThat(TestAuth.<String>read(TestAuth.body(paused), "$.householdName")).isEqualTo("Dom");
            assertThat(TestAuth.<String>read(TestAuth.body(paused), "$.restorableUntil")).isNotBlank();
        }
        assertThat(count("""
                SELECT count(*) FROM household
                WHERE id = :id AND purge_after BETWEEN now() + interval '29 days' AND now() + interval '31 days'""",
                household)).isOne();

        // the sources go at once: the pending capture with its job, the originals (the thumbnail stays as a WebP)
        assertThat(sources.stripDeleted(50)).isPositive();
        assertThat(count("SELECT count(*) FROM capture WHERE id = :id", pending)).isZero();
        assertThat(count("SELECT count(*) FROM job WHERE capture_id = :id", pending)).isZero();
        assertThat(count("SELECT count(*) FROM capture_attachment WHERE capture_id = :id", recipe[1])).isZero();
        assertThat(blobs.exists((String) recipe[2])).isFalse();
        assertThat(jdbc.sql("SELECT thumbnail_blob FROM recipe WHERE id = :id").param("id", recipe[0])
                .query(String.class).single()).isNotNull().isNotEqualTo(recipe[2]);
        assertThat(count("SELECT count(*) FROM recipe WHERE id = :id AND deleted_at IS NULL", recipe[0])).isOne();
        assertThat(count("SELECT count(*) FROM household WHERE id = :id AND sources_removed_at IS NOT NULL", household))
                .isOne();

        // the recipes wait for the period
        assertThat(purge.purgeHousehold(household)).isFalse();
        assertThat(count("SELECT count(*) FROM household WHERE id = :id", household)).isOne();
    }

    @Test
    void theOwnersLoginLeadsOnlyToTheRestoreAndPausedDevicesComeBack() throws IOException {
        String member = TestAuth.read(TestAuth.pair(mvc, TestAuth.pairingCode(mvc, owner), "Kuba", "Tablet"), "$.token");
        photoRecipe(owner);
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);

        // a login shows the deleted household instead of opening it; founding a new one is refused
        String view = TestAuth.body(mvc.post().uri("/v1/admin/test-tickets").header(HttpHeaders.AUTHORIZATION,
                TestAuth.adminBasic()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\"}".formatted(email)).exchange());
        assertThat(TestAuth.<Object>read(view, "$.household")).isNull();
        assertThat(TestAuth.<String>read(view, "$.deletedHousehold.name")).isEqualTo("Dom");
        assertThat(TestAuth.<Integer>read(view, "$.deletedHousehold.recipes")).isEqualTo(1);
        var founding = TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ewa", "deviceName": "Nowy"}""".formatted(TestAuth.ticket(mvc, email)));
        assertThat(founding).hasStatus(409);
        assertThat(TestAuth.<String>read(TestAuth.body(founding), "$.error")).isEqualTo("household_deleted");
        assertThat(TestAuth.<String>read(TestAuth.body(founding), "$.restorableUntil")).isNotBlank();

        // restored from the owner's paused phone: no new device, both devices work again
        var restored = post("/v1/auth/household/restore", owner,
                "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, email)));
        assertThat(restored).hasStatusOk();
        assertThat(TestAuth.<Object>read(TestAuth.body(restored), "$.token")).isNull();
        assertThat(TestAuth.<Boolean>read(TestAuth.body(restored), "$.me.owner")).isTrue();
        assertThat(TestAuth.<String>read(TestAuth.body(restored), "$.me.ownerConfirmedUntil")).isNotNull();
        assertThat(send(HttpMethod.GET, "/v1/me", member, null)).hasStatusOk();
        assertThat(send(HttpMethod.GET, "/v1/me", owner, null)).hasStatusOk();
        assertThat(count("SELECT count(*) FROM recipe WHERE household_id = :id AND deleted_at IS NULL", household))
                .isPositive();

        // again: nothing to restore
        assertThat(post("/v1/auth/household/restore", null, "{\"ticket\": \"%s\", \"deviceName\": \"X\"}"
                .formatted(TestAuth.ticket(mvc, email)))).hasStatus(409).bodyJson().extractingPath("$.error")
                .isEqualTo("household_not_deleted");
    }

    @Test
    void aFreshStartFromANewPhoneDropsRecipesAndCapturesButKeepsThePeople() throws IOException {
        String member = TestAuth.read(TestAuth.pair(mvc, TestAuth.pairingCode(mvc, owner), "Kuba", "Tablet"), "$.token");
        Object[] recipe = photoRecipe(owner);
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);

        var restored = post("/v1/auth/household/restore", null, """
                {"ticket": "%s", "freshStart": true, "deviceName": "Nowy telefon"}""".formatted(TestAuth.ticket(mvc, email)));
        assertThat(restored).hasStatusOk();
        String token = TestAuth.read(TestAuth.body(restored), "$.token");
        assertThat(token).startsWith("rd_");
        assertThat(TestAuth.<Boolean>read(TestAuth.body(restored), "$.me.owner")).isTrue();
        assertThat(count("SELECT count(*) FROM recipe WHERE id = :id AND deleted_at IS NOT NULL", recipe[0])).isOne();
        assertThat(count("""
                SELECT count(*) FROM recipe WHERE household_id = :id AND deleted_at IS NULL""", household)).isZero();
        assertThat(send(HttpMethod.GET, "/v1/me", member, null)).hasStatusOk();
    }

    @Test
    void afterThePeriodEverythingGoesButTheFreeAiTrace() throws IOException {
        photoRecipe(owner);
        // the free AI trace of the founding login is no part of the household: it stays
        long traces = jdbc.sql("SELECT count(*) FROM free_ai_trace").query(Long.class).single();
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);
        periodOver();

        assertThat(purge.purgeHousehold(household)).isTrue();
        assertThat(count("SELECT count(*) FROM household WHERE id = :id", household)).isZero();
        assertThat(count("SELECT count(*) FROM recipe WHERE household_id = :id", household)).isZero();
        assertThat(send(HttpMethod.GET, "/v1/me", owner, null)).hasStatus(401);
        assertThat(jdbc.sql("SELECT count(*) FROM free_ai_trace").query(Long.class).single()).isEqualTo(traces);
        // the address is free again
        assertThat(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ewa", "deviceName": "Nowy"}""".formatted(TestAuth.ticket(mvc, email))))
                .hasStatus(201);
    }

    @Test
    void anEmptyHouseholdIsDeletedForGoodAtOnce() {
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);
        var revoked = send(HttpMethod.GET, "/v1/me", owner, null);
        assertThat(revoked).hasStatus(401);
        assertThat(TestAuth.<String>read(TestAuth.body(revoked), "$.reason")).isEqualTo("household_deleted");
        assertThat(purge.purgeHousehold(household)).isTrue();
    }

    @Test
    void theLoginOfAHouseholdDeletedForGoodFoundsANewOneBeforeThePurge() {
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);
        var ticket = mvc.post().uri("/v1/admin/test-tickets").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\": \"%s\"}".formatted(email)).exchange();
        assertThat(ticket).hasStatusOk();
        String body = TestAuth.body(ticket);
        assertThat(TestAuth.<Object>read(body, "$.household")).isNull();
        assertThat(TestAuth.<Object>read(body, "$.deletedHousehold")).isNull();
        assertThat(TestAuth.<Boolean>read(body, "$.addressTaken")).isFalse();
        var founded = TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ewa", "deviceName": "Pixel"}""".formatted(TestAuth.<String>read(body, "$.ticket")));
        assertThat(founded).hasStatus(201);
        assertThat(TestAuth.<String>read(TestAuth.body(founded), "$.me.household.householdId"))
                .isNotEqualTo(household.toString());
        assertThat(purge.purgeHousehold(household)).isTrue();
    }

    @Test
    void afterAFreshStartTheHouseholdIsEmptyAndADeleteIsForGoodAtOnce() throws IOException {
        photoRecipe(owner);
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);
        var restored = post("/v1/auth/household/restore", owner, """
                {"ticket": "%s", "freshStart": true}""".formatted(TestAuth.ticket(mvc, email)));
        assertThat(restored).hasStatusOk();
        // the capture of the deleted recipe stays until its purge, but nothing in it can be restored
        assertThat(count("SELECT count(*) FROM capture WHERE household_id = :id", household)).isOne();

        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);
        var revoked = send(HttpMethod.GET, "/v1/me", owner, null);
        assertThat(revoked).hasStatus(401);
        assertThat(TestAuth.<String>read(TestAuth.body(revoked), "$.reason")).isEqualTo("household_deleted");
    }

    @Test
    void aWaitingCaptureKeepsAHouseholdFromBeingEmpty() {
        pendingCapture(owner);
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);
        assertThat(send(HttpMethod.GET, "/v1/me", owner, null)).hasStatus(403);
    }

    @Test
    void aPausedDeviceCanDisconnectItself() throws IOException {
        String member = TestAuth.read(TestAuth.pair(mvc, TestAuth.pairingCode(mvc, owner), "Kuba", "Tablet"), "$.token");
        photoRecipe(owner);
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);

        assertThat(post("/v1/devices/disconnect", member, "{}")).hasStatus(204);
        assertThat(post("/v1/devices/disconnect", null, "{}")).hasStatus(401);
        assertThat(post("/v1/auth/household/restore", owner, "{\"ticket\": \"%s\"}".formatted(TestAuth.ticket(mvc, email))))
                .hasStatusOk();
        assertThat(send(HttpMethod.GET, "/v1/me", member, null)).hasStatus(401);
        assertThat(send(HttpMethod.GET, "/v1/me", owner, null)).hasStatusOk();
    }

    @Test
    void theWebsitesLinkDeletesOnlyOnTheButtonAndOnlyOnce() throws IOException {
        String address = "usun-" + sfx + "@example.org";
        int before = mail.to(address).size();
        assertThat(post("/v1/auth/email/start", null, "{\"email\": \"%s\"}".formatted(address))).hasStatus(202);
        String code = mail.code(address, before + 1);
        String ticket = TestAuth.read(TestAuth.body(post("/v1/auth/email/verify", null,
                "{\"email\": \"%s\", \"code\": \"%s\"}".formatted(address, code))), "$.ticket");
        String founded = TestAuth.body(TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ola", "deviceName": "Pixel"}""".formatted(ticket)));
        String token = TestAuth.read(founded, "$.token");
        UUID id = UUID.fromString(TestAuth.read(founded, "$.me.household.householdId"));
        photoRecipe(token);

        // an unknown address gets the same answer and no mail
        assertThat(post("/v1/auth/deletion/start", null, "{\"email\": \"nikt-%s@example.org\"}".formatted(sfx)))
                .hasStatus(202);
        assertThat(mail.to("nikt-" + sfx + "@example.org")).isEmpty();

        int mails = mail.to(address).size();
        assertThat(post("/v1/auth/deletion/start", null, "{\"email\": \"%s\"}".formatted(address.toUpperCase())))
                .hasStatus(202);
        Matcher m = LINK.matcher(mail.await(address, mails + 1).text());
        assertThat(m.find()).isTrue();
        String link = m.group(1);

        var preview = post("/v1/auth/deletion/preview", null, "{\"token\": \"%s\"}".formatted(link));
        assertThat(preview).hasStatusOk();
        assertThat(TestAuth.<Integer>read(TestAuth.body(preview), "$.recipes")).isEqualTo(1);
        assertThat(TestAuth.<Integer>read(TestAuth.body(preview), "$.restoreDays")).isEqualTo(30);
        assertThat(send(HttpMethod.GET, "/v1/me", token, null)).hasStatusOk(); // looking deletes nothing

        var confirmed = post("/v1/auth/deletion/confirm", null, "{\"token\": \"%s\"}".formatted(link));
        assertThat(confirmed).hasStatusOk();
        assertThat(TestAuth.<String>read(TestAuth.body(confirmed), "$.restorableUntil")).isNotBlank();
        assertThat(send(HttpMethod.GET, "/v1/me", token, null)).hasStatus(403);
        assertThat(count("SELECT count(*) FROM household WHERE id = :id AND deleted_at IS NOT NULL", id)).isOne();
        assertThat(post("/v1/auth/deletion/confirm", null, "{\"token\": \"%s\"}".formatted(link))).hasStatus(403)
                .bodyJson().extractingPath("$.error").isEqualTo("invalid_deletion_link");
        assertThat(jdbc.sql("SELECT count(*) FROM household_deletion_link WHERE household_id = :id")
                .param("id", id).query(Long.class).single()).isOne();
    }

    @Test
    void theAdminRestoresSendsALoginCodeAndPurges() throws IOException {
        photoRecipe(owner);
        assertThat(send(HttpMethod.DELETE, "/v1/household", owner, null)).hasStatus(204);

        var restored = mvc.post().uri("/v1/admin/households/{id}/restore", household)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
        assertThat(restored).hasStatusOk();
        assertThat(TestAuth.<Object>read(TestAuth.body(restored), "$.deletedAt")).isNull();
        assertThat(send(HttpMethod.GET, "/v1/me", owner, null)).hasStatusOk();

        // the owner logs in with Google: no address for a code
        assertThat(mvc.post().uri("/v1/admin/households/{id}/login-code", household)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"address\": \"backup\"}")).hasStatus(409).bodyJson().extractingPath("$.error")
                .isEqualTo("no_code_address");

        assertThat(mvc.post().uri("/v1/admin/households/{id}/purge", household)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())).hasStatus(204);
        assertThat(count("SELECT count(*) FROM household WHERE id = :id", household)).isZero();
        assertThat(jdbc.sql("SELECT string_agg(action, ',' ORDER BY created_at) FROM admin_action WHERE household_id = :id")
                .param("id", household).query(String.class).single()).isEqualTo("restore,purge");
    }

    private static byte[] jpeg() throws IOException {
        BufferedImage image = new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color((int) (Math.random() * 0xFFFFFF)));
        g.fillRect(0, 0, 400, 300);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }
}
