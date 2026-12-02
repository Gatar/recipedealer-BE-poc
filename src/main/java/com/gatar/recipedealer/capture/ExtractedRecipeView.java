package com.gatar.recipedealer.capture;

import java.util.Map;

import tools.jackson.databind.node.ObjectNode;

/**
 * The full content of one extracted recipe ({@code GET /v1/captures/{captureId}/extracted/{index}}), so a client can
 * compare it with the recipe it would update before deciding. {@code recipe} follows {@code $defs/recipe} of the
 * capture contract version {@code schemaVersion}.
 */
public record ExtractedRecipeView(int index, int schemaVersion, boolean needsReview, ObjectNode recipe,
                                  Map<String, String> provenance) {
}
