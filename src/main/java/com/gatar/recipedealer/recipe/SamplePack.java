package com.gatar.recipedealer.recipe;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.capture.CaptureSchemaValidator;
import com.gatar.recipedealer.household.StarterLanguage;
import com.gatar.recipedealer.recipe.RecipeRepository.Origin;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sample pack copied into every household founded by a login (docs/accounts-simplification.md §3), in Polish or
 * English ({@link StarterLanguage}): the same dishes, one file per language. Each recipe gets the file's pack name in {@code recipe.sample_pack}: the server recognizes sample recipes only by that marker (recipe
 * limit), never by title or content, because the pack changes. They are ordinary, editable recipes otherwise. The app
 * bundles a copy of both files for its preview mode ({@code RecipeDealerAndroid/app/src/main/assets/samples/}).
 */
@Component
public class SamplePack {

    static final Map<StarterLanguage, String> RESOURCES = Map.of(
            StarterLanguage.POLISH, "/samples/starter.json",
            StarterLanguage.ENGLISH, "/samples/starter-en.json");

    record Pack(String name, List<JsonNode> recipes) {
    }

    private final JdbcClient jdbc;
    private final RevisionService revisions;
    private final Map<StarterLanguage, Pack> packs = new EnumMap<>(StarterLanguage.class);

    public SamplePack(JdbcClient jdbc, RevisionService revisions, CaptureSchemaValidator validator, JsonMapper json) {
        this.jdbc = jdbc;
        this.revisions = revisions;
        for (StarterLanguage language : StarterLanguage.values()) {
            packs.put(language, load(RESOURCES.get(language), validator, json));
        }
    }

    private static Pack load(String resource, CaptureSchemaValidator validator, JsonMapper json) {
        try (InputStream in = SamplePack.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException(resource + " is missing");
            }
            JsonNode root = json.readTree(in);
            List<JsonNode> recipes = new ArrayList<>();
            for (JsonNode recipe : root.path("recipes")) {
                validator.validateRecipe(recipe);
                RecipeLimits.check(recipe);
                recipes.add(recipe);
            }
            Pack pack = new Pack(root.path("pack").asString(), List.copyOf(recipes));
            if (pack.name().isBlank() || pack.recipes().isEmpty()) {
                throw new IllegalStateException(resource + " needs a pack name and recipes");
            }
            return pack;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Pack pack(StarterLanguage language) {
        return packs.get(language);
    }

    /** Copies the pack into a new household, as user revisions of its founder (shown in the history). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void copyInto(UUID householdId, UUID founderPersonId, StarterLanguage language) {
        Pack pack = pack(language);
        for (JsonNode recipe : pack.recipes()) {
            var content = new RevisionService.Content(recipe, CaptureSchemaValidator.RECIPE_SCHEMA_VERSION, Origin.USER,
                    null, null, founderPersonId, null, false);
            UUID recipeId = revisions.createRecipe(householdId, content).recipeId();
            jdbc.sql("UPDATE recipe SET sample_pack = :pack WHERE id = :id")
                    .param("pack", pack.name()).param("id", recipeId).update();
        }
    }
}
