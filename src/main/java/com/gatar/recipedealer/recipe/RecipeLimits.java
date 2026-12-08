package com.gatar.recipedealer.recipe;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.springframework.http.HttpStatus;

import com.gatar.recipedealer.web.ApiException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Size limits of a recipe the user saves (docs/accounts-simplification.md §14, measured 2026-12-08: the largest recipe
 * on production had a 64-character title, 20 ingredients, 23 steps and 3.7 KB of content). Machine revisions from
 * captures are not limited here.
 */
public final class RecipeLimits {

    /** All text of the recipe (every string value, UTF-8), about 30–40 pages of A4. */
    public static final int MAX_TEXT_BYTES = 64 * 1024;
    public static final int MAX_TITLE_CHARS = 200;
    public static final int MAX_INGREDIENTS = 200;
    public static final int MAX_STEPS = 100;

    private RecipeLimits() {
    }

    /**
     * 400 {@code recipe_too_large} over a limit. Returns the recipe with at most one entry in {@code images} (only the
     * first one is shown; extra ones are dropped, not refused).
     */
    public static JsonNode check(JsonNode recipe) {
        List<String> problems = new ArrayList<>();
        String title = recipe.path("title").isString() ? recipe.path("title").asString() : "";
        if (title.codePointCount(0, title.length()) > MAX_TITLE_CHARS) {
            problems.add("title is longer than " + MAX_TITLE_CHARS + " characters");
        }
        int ingredients = items(recipe.path("ingredientGroups"));
        if (ingredients > MAX_INGREDIENTS) {
            problems.add(ingredients + " ingredients, at most " + MAX_INGREDIENTS);
        }
        int steps = items(recipe.path("stepGroups"));
        if (steps > MAX_STEPS) {
            problems.add(steps + " steps, at most " + MAX_STEPS);
        }
        long bytes = textBytes(recipe);
        if (bytes > MAX_TEXT_BYTES) {
            problems.add("the text has " + bytes + " bytes, at most " + MAX_TEXT_BYTES);
        }
        if (!problems.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "recipe_too_large", String.join("; ", problems));
        }
        JsonNode images = recipe.path("images");
        if (images.isArray() && images.size() > 1 && recipe instanceof ObjectNode object) {
            ObjectNode copy = object.deepCopy();
            ArrayNode first = copy.putArray("images");
            first.add(images.get(0));
            return copy;
        }
        return recipe;
    }

    private static int items(JsonNode groups) {
        int count = 0;
        for (JsonNode group : groups) {
            count += group.path("items").size();
        }
        return count;
    }

    private static long textBytes(JsonNode node) {
        if (node.isString()) {
            return node.asString().getBytes(StandardCharsets.UTF_8).length;
        }
        long sum = 0;
        for (JsonNode child : node) {
            sum += textBytes(child);
        }
        return sum;
    }
}
