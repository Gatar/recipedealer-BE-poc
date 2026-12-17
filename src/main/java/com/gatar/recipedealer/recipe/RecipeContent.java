package com.gatar.recipedealer.recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.gatar.recipedealer.common.Hashing;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Read helpers for the recipe DTO (the {@code recipe} object of the capture contract), kept as a JSON tree. */
public final class RecipeContent {

    private static final JsonMapper CANONICAL = JsonMapper.builder().build();

    private RecipeContent() {
    }

    /** SHA-256 of the JSON with object keys sorted, so equal content gives an equal hash. */
    public static String contentHash(JsonNode recipe) {
        return Hashing.sha256Hex(CANONICAL.writeValueAsBytes(sorted(recipe)));
    }

    public static String title(JsonNode recipe) {
        JsonNode title = recipe.get("title");
        return title == null || title.isNull() || title.asString().isBlank() ? null : title.asString().strip();
    }

    /** {@code images[0]} as written (a URL or {@code blob:<sha256>}), or null. */
    public static String firstImage(JsonNode recipe) {
        JsonNode images = recipe.get("images");
        return images == null || !images.isArray() || images.isEmpty() || !images.get(0).isString()
                ? null : images.get(0).asString().strip();
    }

    /** The main photo: {@code images[0]} if it is an http(s) URL. */
    public static String mainImage(JsonNode recipe) {
        JsonNode images = recipe.get("images");
        if (images == null || !images.isArray() || images.isEmpty() || !images.get(0).isString()) {
            return null;
        }
        String url = images.get(0).asString().strip();
        return url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7) ? url : null;
    }

    public static boolean hasImages(JsonNode recipe) {
        JsonNode images = recipe == null ? null : recipe.get("images");
        return images != null && images.isArray() && !images.isEmpty();
    }

    /**
     * {@code recipe} with the photos of {@code from} when it has none of its own: an LLM answer never carries photos,
     * and a new reading of a recipe must not drop the photo it had.
     */
    public static JsonNode keepingImagesOf(JsonNode recipe, JsonNode from) {
        if (hasImages(recipe) || !hasImages(from) || !recipe.isObject()) {
            return recipe;
        }
        ObjectNode copy = ((ObjectNode) recipe).deepCopy();
        copy.set("images", from.get("images").deepCopy());
        return copy;
    }

    /** {@code recipe} without its http(s) photos ({@code blob:} refs stay); the same object when it has none. */
    public static ObjectNode withoutWebImages(ObjectNode recipe) {
        if (!(recipe.get("images") instanceof ArrayNode images)) {
            return recipe;
        }
        ArrayNode kept = JsonNodeFactory.instance.arrayNode();
        images.forEach(image -> {
            String url = image.isString() ? image.asString().strip() : "";
            if (!url.regionMatches(true, 0, "https://", 0, 8) && !url.regionMatches(true, 0, "http://", 0, 7)) {
                kept.add(image);
            }
        });
        if (kept.size() == images.size()) {
            return recipe;
        }
        ObjectNode copy = recipe.deepCopy();
        copy.set("images", kept);
        return copy;
    }

    public static List<String> ingredientLines(JsonNode recipe) {
        return lines(recipe, "ingredientGroups");
    }

    public static List<String> stepLines(JsonNode recipe) {
        return lines(recipe, "stepGroups");
    }

    public static boolean hasIngredients(JsonNode recipe) {
        return !ingredientLines(recipe).isEmpty();
    }

    public static boolean hasSteps(JsonNode recipe) {
        return !stepLines(recipe).isEmpty();
    }

    public static String ingredientsText(JsonNode recipe) {
        List<String> lines = ingredientLines(recipe);
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    private static List<String> lines(JsonNode recipe, String groupsField) {
        List<String> lines = new ArrayList<>();
        JsonNode groups = recipe.get(groupsField);
        if (groups == null || !groups.isArray()) {
            return lines;
        }
        for (JsonNode group : groups) {
            JsonNode items = group.get("items");
            if (items != null && items.isArray()) {
                for (JsonNode item : items) {
                    if (item.isString() && !item.asString().isBlank()) {
                        lines.add(item.asString().strip());
                    }
                }
            }
        }
        return lines;
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> fields = new TreeMap<>();
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                fields.put(field.getKey(), sorted(field.getValue()));
            }
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            fields.forEach(result::set);
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> result.add(sorted(element)));
            return result;
        }
        return node;
    }
}
