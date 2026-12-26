package com.gatar.recipedealer.tag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;

/** A household founded by a login starts with the starter tag catalog in its language. */
@IntegrationTest
class StarterTagsTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    StarterTags starter;

    @Test
    void aFoundedHouseholdGetsTheWholeCatalogInOrder() {
        String catalog = catalog(found("\"language\": \"pl-PL\","));

        assertThat(TestAuth.<List<String>>read(catalog, "$.categories[*].name"))
                .containsExactlyElementsOf(starter.categories().stream().map(c -> c.item().name()).toList());
        assertThat(TestAuth.<List<String>>read(catalog, "$.categories[*].tags[*].id"))
                .containsExactlyElementsOf(starter.categories().stream()
                        .flatMap(c -> c.tags().stream().map(t -> c.item().name() + ":" + t.name())).toList());
        assertThat(TestAuth.<String>read(catalog, "$.categories[0].title")).isEqualTo("Posiłek");
        assertThat(TestAuth.<String>read(catalog, "$.categories[0].tags[0].title")).isEqualTo("Śniadanie");
    }

    @Test
    void titlesArePolishWithoutALanguageAndEnglishForTheOthers() {
        assertThat(firstTitle(found(""))).isEqualTo("Posiłek");
        assertThat(firstTitle(found("\"language\": \"en-GB\","))).isEqualTo("Meal");
        assertThat(firstTitle(found("\"language\": \"de\","))).isEqualTo("Meal");
    }

    @Test
    void aLaterLoginKeepsTheHouseholdsCatalog() {
        String email = TestAuth.testEmail("tags-" + UUID.randomUUID());
        String token = TestAuth.read(TestAuth.found(mvc, email, "Ania"), "$.token");
        assertThat(TestAuth.send(mvc, HttpMethod.DELETE, "/v1/tags/categories/equipment", token, null)).hasStatusOk();

        var again = TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ola", "language": "en", "deviceName": "Tablet"}"""
                .formatted(TestAuth.ticket(mvc, email)));
        assertThat(again).hasStatus(201);
        String catalog = catalog(TestAuth.body(again));
        assertThat(TestAuth.<List<String>>read(catalog, "$.categories[*].name")).hasSize(starter.categories().size() - 1)
                .doesNotContain("equipment");
        assertThat(TestAuth.<String>read(catalog, "$.categories[0].title")).isEqualTo("Posiłek");
    }

    /** The app's filter pills cut long titles. */
    @Test
    void titlesAreShort() {
        assertThat(starter.categories()).flatExtracting(StarterTags.Category::tags)
                .allSatisfy(tag -> assertThat(List.of(((StarterTags.Item) tag).polish(), ((StarterTags.Item) tag).english()))
                        .allSatisfy(title -> assertThat(title).hasSizeLessThanOrEqualTo(20)));
    }

    private String found(String language) {
        var result = TestAuth.session(mvc, """
                {"ticket": "%s", "personName": "Ania", %s "deviceName": "Pixel"}"""
                .formatted(TestAuth.ticket(mvc, TestAuth.testEmail("tags-" + UUID.randomUUID())), language));
        assertThat(result).hasStatus(201);
        return TestAuth.body(result);
    }

    private String catalog(String session) {
        var result = TestAuth.send(mvc, HttpMethod.GET, "/v1/tags", TestAuth.read(session, "$.token"), null);
        assertThat(result).hasStatusOk();
        return TestAuth.body(result);
    }

    private String firstTitle(String session) {
        return TestAuth.read(catalog(session), "$.categories[0].title");
    }
}
