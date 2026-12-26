package com.gatar.recipedealer.recipe;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.household.StarterLanguage;

/**
 * The sample pack (docs/accounts-simplification.md §3): a household founded by a login gets its recipes, marked by
 * {@code sample_pack}; they are listed with {@code sample: true}, stay outside the recipe limit, also after an edit.
 */
@IntegrationTest
class SamplePackTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    SamplePack pack;

    @Autowired
    Households households;

    @Test
    void aFoundedHouseholdGetsTheSamplePackOutsideTheLimit() {
        String session = TestAuth.found(mvc, TestAuth.testEmail("sample-" + UUID.randomUUID()), "Ania");
        String token = TestAuth.read(session, "$.token");
        UUID householdId = UUID.fromString(TestAuth.read(session, "$.me.household.householdId"));
        // the session's own view already leaves the samples out of the counter
        assertThat(TestAuth.<Integer>read(session, "$.me.household.usage.recipes")).isZero();

        var feed = TestAuth.send(mvc, HttpMethod.GET, "/v1/recipes", token, null);
        assertThat(feed).hasStatus(200);
        String body = TestAuth.body(feed);
        List<Boolean> samples = TestAuth.read(body, "$.items[*].sample");
        SamplePack.Pack polish = pack.pack(StarterLanguage.POLISH);
        assertThat(samples).hasSize(polish.recipes().size()).containsOnly(true);
        List<String> titles = TestAuth.read(body, "$.items[*].recipe.title");
        assertThat(titles).contains("Placki ziemniaczane");
        assertThat(jdbc.sql("SELECT count(*) FROM recipe WHERE household_id = :h AND sample_pack = :p")
                .param("h", householdId).param("p", polish.name()).query(Long.class).single()).isEqualTo(polish.recipes().size());

        String recipeId = TestAuth.<List<String>>read(body, "$.items[*].recipeId").getFirst();
        var view = TestAuth.send(mvc, HttpMethod.GET, "/v1/recipes/" + recipeId, token, null);
        assertThat(TestAuth.<Boolean>read(TestAuth.body(view), "$.sample")).isTrue();

        // a limit of 1 recipe: the samples do not fill it, an edited sample still does not count
        jdbc.sql("""
                        INSERT INTO household_limit (household_id, name, value) VALUES (:h, 'recipes', 1)
                        ON CONFLICT (household_id, name) DO UPDATE SET value = 1, valid_until = NULL""")
                .param("h", householdId).update();
        assertThat(households.fullRecipeLimit(householdId)).isNull();
        String lockId = TestAuth.read(TestAuth.body(TestAuth.send(mvc, HttpMethod.POST,
                "/v1/recipes/" + recipeId + "/lock", token, null)), "$.lockId");
        var saved = mvc.post().uri("/v1/recipes/" + recipeId + "/revisions")
                .header("Authorization", TestAuth.bearer(token)).header("Lock-Id", lockId)
                .header("If-Match", "\"" + TestAuth.read(TestAuth.body(view), "$.headRevisionId") + "\"")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("""
                        {"title": "Moje naleśniki", "ingredientGroups": [{"items": ["mąka"]}],
                         "stepGroups": [{"items": ["smaż"]}]}""")
                .exchange();
        assertThat(saved).hasStatus(201);
        assertThat(households.fullRecipeLimit(householdId)).isNull();
        var me = TestAuth.send(mvc, HttpMethod.GET, "/v1/me", token, null);
        assertThat(TestAuth.<Integer>read(TestAuth.body(me), "$.household.usage.recipes")).isZero();
    }

    /** Polish for {@code pl} and for apps that send no language, English for every other one. */
    @ParameterizedTest
    @CsvSource({"pl, POLISH", "pl-PL, POLISH", "en-GB, ENGLISH", "de, ENGLISH", ", POLISH"})
    void theSamplesAreInTheAppsLanguage(String language, StarterLanguage expected) {
        var result = TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ania", %s "deviceName": "Pixel"}"""
                .formatted(TestAuth.ticket(mvc, TestAuth.testEmail("sample-" + UUID.randomUUID())),
                        language == null ? "" : "\"language\": \"" + language + "\","));
        assertThat(result).hasStatus(201);
        String session = TestAuth.body(result);
        // both packs stay outside the recipe limit
        assertThat(TestAuth.<Integer>read(session, "$.me.household.usage.recipes")).isZero();

        String body = TestAuth.body(TestAuth.send(mvc, HttpMethod.GET, "/v1/recipes",
                TestAuth.read(session, "$.token"), null));
        assertThat(TestAuth.<List<String>>read(body, "$.items[*].recipe.title")).containsExactlyInAnyOrderElementsOf(
                pack.pack(expected).recipes().stream().map(r -> r.path("title").asString()).toList());
        assertThat(TestAuth.<List<String>>read(body, "$.items[*].recipe.language"))
                .containsOnly(expected == StarterLanguage.POLISH ? "pl" : "en");
        assertThat(TestAuth.<List<Boolean>>read(body, "$.items[*].sample")).containsOnly(true);
    }

    @Test
    void theDefaultHouseholdHasNoSamples() {
        assertThat(jdbc.sql("SELECT count(*) FROM recipe WHERE household_id = :h AND sample_pack IS NOT NULL")
                .param("h", Households.DEFAULT_ID).query(Long.class).single()).isZero();
    }
}
