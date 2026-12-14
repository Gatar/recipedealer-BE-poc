package com.gatar.recipedealer.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockPart;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestCaptures;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.processing.JobWorker;
import com.jayway.jsonpath.JsonPath;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@IntegrationTest
class HouseholdExportTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DeviceTokenService tokens;

    @Autowired
    JobWorker worker;

    @Autowired
    HouseholdExportService exports;

    @Test
    void everyPersonExportsTheWholeHouseholdOncePer30Days() throws IOException {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        String email = TestAuth.testEmail("export-" + sfx);
        String founded = TestAuth.found(mvc, email, "Owner " + sfx);
        String ownerToken = TestAuth.read(founded, "$.token");
        String memberToken = TestAuth.read(TestAuth.pair(mvc, TestAuth.pairingCode(mvc, ownerToken), "Member " + sfx,
                "Tablet"), "$.token");

        // the member's recipe, edited with an uploaded photo (two revisions)
        UUID recipe = TestCaptures.newRecipe(mvc, memberToken, worker, TestCaptures.webCapture(UUID.randomUUID(),
                "https://export-" + sfx + ".pl/bigos", "Bigos eksport " + sfx));
        var upload = mvc.post().uri("/v1/blobs").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(memberToken))
                .multipart().part(new MockPart("image", "photo.png", png(), MediaType.IMAGE_PNG)).exchange();
        assertThat(upload).hasStatus(201);
        String photo = JsonPath.read(TestAuth.body(upload), "$.blob");
        assertThat(saveWithImage(memberToken, recipe, "blob:" + photo)).hasStatus(201);

        // another household's recipe never shows up
        String otherToken = otherHousehold(sfx);
        UUID foreign = TestCaptures.newRecipe(mvc, otherToken, worker, TestCaptures.webCapture(UUID.randomUUID(),
                "https://export-" + sfx + ".pl/obcy", "Obcy " + sfx));

        var result = export(memberToken);
        assertThat(result).hasStatusOk();
        assertThat(result.getResponse().getContentType()).isEqualTo("application/zip");
        assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION))
                .startsWith("attachment; filename=\"recipedealer-export-");
        Map<String, byte[]> zip = unzip(result.getResponse().getContentAsByteArray());
        String json = new String(zip.get("export.json"), StandardCharsets.UTF_8);

        assertThat((Integer) JsonPath.read(json, "$.exportVersion")).isEqualTo(1);
        assertThat((List<String>) JsonPath.read(json, "$.logins[*].email")).containsExactly(email);
        assertThat((List<String>) JsonPath.read(json, "$.persons[*].name")).containsExactly("Owner " + sfx, "Member " + sfx);
        assertThat((List<Object>) JsonPath.read(json, "$.devices[*]")).hasSize(2);
        assertThat((List<String>) JsonPath.read(json, "$.recipes[*].recipeId")).contains(recipe.toString())
                .doesNotContain(foreign.toString());
        String path = "$.recipes[?(@.recipeId == '" + recipe + "')]";
        assertThat((List<String>) JsonPath.read(json, path + ".revisions[0].origin")).containsExactly("MACHINE");
        assertThat((List<String>) JsonPath.read(json, path + ".revisions[-1:].origin")).containsExactly("USER");
        assertThat((List<String>) JsonPath.read(json, path + ".revisions[-1:].personName")).containsExactly("Member " + sfx);
        String photoPath = "photos/" + photo + ".webp";
        assertThat((List<List<String>>) JsonPath.read(json, path + ".photos")).containsExactly(List.of(photoPath));
        assertThat(zip).containsKey(photoPath);
        assertThat((List<String>) JsonPath.read(json, "$.captures[*].sourceUrl"))
                .contains("https://export-" + sfx + ".pl/bigos").doesNotContain("https://export-" + sfx + ".pl/obcy");
        assertThat(json).doesNotContain("hash").doesNotContain("Obcy " + sfx);

        // the limit is the household's: the owner's device waits too, another household does not
        var again = export(ownerToken);
        assertThat(again).hasStatus(429);
        assertThat(TestAuth.body(again)).contains("export_limit_reached").contains("nextExportAt");
        assertThat(export(otherToken)).hasStatusOk();

        // the admin exports without a limit and does not use it up
        var admin = mvc.get().uri("/v1/admin/households/{id}/export", (String) TestAuth.read(founded, "$.me.household.householdId"))
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()).exchange();
        assertThat(admin).hasStatusOk();
        String adminJson = new String(unzip(admin.getResponse().getContentAsByteArray()).get("export.json"),
                StandardCharsets.UTF_8);
        assertThat((List<String>) JsonPath.read(adminJson, "$.exports[*].source")).containsExactly("app");
        assertThat(mvc.get().uri("/v1/admin/households/{id}/export", Ids.newId())
                .header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())).hasStatus(404);
        assertThat(mvc.get().uri("/v1/admin/households/{id}/export", Ids.newId())).hasStatus(401);
    }

    @Test
    void aFailedExportDoesNotCount() {
        UUID household = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, 'Export failed')").param("id", household).update();
        var device = tokens.enroll(household, "Failing " + household.toString().substring(0, 8), "phone");

        UUID exportId = exports.startApp(household, device.deviceId());
        // while it is being written, a second one is refused
        assertThat(export(device.token())).hasStatus(409);
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("connection reset");
            }
        };
        assertThatThrownBy(() -> exports.write(exportId, household, broken)).isInstanceOf(IOException.class);
        assertThat(jdbc.sql("SELECT failed_at IS NOT NULL FROM household_export WHERE id = :id").param("id", exportId)
                .query(Boolean.class).single()).isTrue();

        assertThat(export(device.token())).hasStatusOk();
        assertThat(export(device.token())).hasStatus(429);
    }

    private String otherHousehold(String sfx) {
        UUID household = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, :name)").param("id", household)
                .param("name", "Export other " + sfx).update();
        return tokens.enroll(household, "Other " + sfx, "phone").token();
    }

    private MvcTestResult export(String token) {
        return TestAuth.send(mvc, HttpMethod.POST, "/v1/household/export", token, null);
    }

    private static Map<String, byte[]> unzip(byte[] content) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.put(entry.getName(), zip.readAllBytes());
            }
        }
        return entries;
    }

    private MvcTestResult saveWithImage(String token, UUID recipeId, String image) {
        String lock = JsonPath.read(TestAuth.body(mvc.post().uri("/v1/recipes/{id}/lock", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange()), "$.lockId");
        String view = TestAuth.body(mvc.get().uri("/v1/recipes/{id}", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token)).exchange());
        ObjectNode recipe = (ObjectNode) JSON.readTree(view).get("recipe");
        recipe.putArray("images").add(image);
        return mvc.post().uri("/v1/recipes/{id}/revisions", recipeId)
                .header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))
                .header("Lock-Id", lock)
                .header(HttpHeaders.IF_MATCH, "\"" + JsonPath.read(view, "$.headRevisionId") + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(recipe.toString())
                .exchange();
    }

    private static byte[] png() throws IOException {
        BufferedImage image = new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color((int) (Math.random() * 0xFFFFFF)));
        g.fillRect(0, 0, 400, 300);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
