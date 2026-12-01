package com.gatar.recipedealer.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The expectation checks of {@link StageRegressionTest}, and the shape of every case in {@code regression/cases}. */
class RegressionExpectationsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static StageRegressionTest.Case result(String expect, String capture, String recipe, String lastStep) {
        var c = new StageRegressionTest.Case("case", Path.of("."), JSON.readTree(expect));
        c.capture = JSON.readTree(capture);
        c.recipe = recipe == null ? null : JSON.readTree(recipe);
        c.lastStep = lastStep;
        return c;
    }

    private static final String DONE = """
            {"status": "done", "reason": null, "recipes": [{"recipeId": "r"}],
             "candidates": [{"title": "Szarlotka", "ingredientCount": 6, "stepCount": 3, "needsReview": false}]}""";
    private static final String RECIPE = """
            {"recipe": {"title": "Szarlotka", "language": "pl"}, "tags": ["meal:dessert"], "thumbnailBlob": "abc"}""";

    @Test
    void passingRecipe() {
        var c = result("""
                {"outcome": "recipe", "lastStep": {"equals": "heuristic"}, "title": {"containsAny": ["SZARLOT"]},
                 "ingredients": {"min": 6, "max": 6}, "steps": {"min": 3}, "language": "pl", "tags": {"min": 1},
                 "photo": true, "needsReview": false}""", DONE, RECIPE, "heuristic");
        assertThat(StageRegressionTest.check(c)).isEmpty();
    }

    @Test
    void failingRecipe() {
        var c = result("""
                {"outcome": "recipe", "lastStep": {"max": "haiku"}, "title": {"containsAny": ["sernik"]},
                 "ingredients": {"min": 8}, "language": "en", "tags": {"min": 2}, "photo": false}""",
                DONE, RECIPE, "sonnet");
        assertThat(StageRegressionTest.check(c)).hasSize(6);
    }

    @Test
    void noRecipe() {
        String view = """
                {"status": "needs_attention", "reason": "AWAITING_EXTRACTION", "noRecipeReason": "incomplete",
                 "recipes": [], "candidates": []}""";
        assertThat(StageRegressionTest.check(result("""
                {"outcome": "no_recipe", "noRecipeReason": "incomplete"}""", view, null, null))).isEmpty();
        assertThat(StageRegressionTest.check(result("""
                {"outcome": "no_recipe", "noRecipeReason": "elsewhere"}""", view, null, null))).hasSize(1);
        assertThat(StageRegressionTest.check(result("""
                {"outcome": "recipe"}""", view, null, null))).hasSize(1);
    }

    @Test
    void baselineDifferencesAreListed() {
        var c = result("{}", DONE, RECIPE, "haiku");
        c.costUsd = 0.05;
        JsonNode before = JSON.readTree("""
                {"status": "done", "reason": "", "noRecipeReason": "", "title": "Szarlotka", "ingredients": 6,
                 "steps": 3, "lastStep": "heuristic", "costUsd": 0.01}""");
        assertThat(StageRegressionTest.compare(c, before)).containsExactly("lastStep: heuristic → haiku",
                "cost $0.0100 → $0.0500");
    }

    @Test
    void everyCaseIsComplete() throws Exception {
        try (Stream<Path> dirs = Files.list(Path.of("regression/cases"))) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                JsonNode capture = JSON.readTree(dir.resolve("capture.json").toFile());
                JsonNode expect = JSON.readTree(dir.resolve("expect.json").toFile());
                assertThat(expect.path("outcome").asString("")).as(dir + " outcome")
                        .isIn("recipe", "no_recipe", "needs_decision");
                for (JsonNode attachment : capture.path("attachments")) {
                    assertThat(dir.resolve("attachments").resolve(attachment.path("name").asString()))
                            .as(dir + " attachment").exists();
                }
            }
        }
    }
}
