package com.gatar.recipedealer.recipe;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.capture.CaptureSchemaValidator;
import com.gatar.recipedealer.recipe.RecipeRepository.Origin;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sample pack copied into every household founded by a login (docs/accounts-simplification.md §3). Each recipe
 * gets the pack's name in {@code recipe.sample_pack}: the server recognizes sample recipes only by that marker (recipe
 * limit), never by title or content, because the pack changes. They are ordinary, editable recipes otherwise. The app
 * bundles a copy of the pack for its preview mode ({@code RecipeDealerAndroid/app/src/main/assets/samples/}).
 */
@Component
public class SamplePack {

    public static final String RESOURCE = "/samples/starter.json";

    private final JdbcClient jdbc;
    private final RevisionService revisions;
    private final String name;
    private final List<JsonNode> recipes;

    public SamplePack(JdbcClient jdbc, RevisionService revisions, CaptureSchemaValidator validator, JsonMapper json) {
        this.jdbc = jdbc;
        this.revisions = revisions;
        try (InputStream in = SamplePack.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is missing");
            }
            JsonNode pack = json.readTree(in);
            this.name = pack.path("pack").asString();
            List<JsonNode> list = new ArrayList<>();
            for (JsonNode recipe : pack.path("recipes")) {
                validator.validateRecipe(recipe);
                RecipeLimits.check(recipe);
                list.add(recipe);
            }
            this.recipes = List.copyOf(list);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (name.isBlank() || recipes.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " needs a pack name and recipes");
        }
    }

    public String name() {
        return name;
    }

    public int size() {
        return recipes.size();
    }

    /** Copies the pack into a new household, as user revisions of its founder (shown in the history). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void copyInto(UUID householdId, UUID founderPersonId) {
        for (JsonNode recipe : recipes) {
            var content = new RevisionService.Content(recipe, CaptureSchemaValidator.RECIPE_SCHEMA_VERSION, Origin.USER,
                    null, null, founderPersonId, null, false);
            UUID recipeId = revisions.createRecipe(householdId, content).recipeId();
            jdbc.sql("UPDATE recipe SET sample_pack = :pack WHERE id = :id")
                    .param("pack", name).param("id", recipeId).update();
        }
    }
}
