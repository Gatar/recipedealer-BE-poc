package com.gatar.recipedealer.processing;

import java.util.ArrayList;
import java.util.List;

import com.gatar.recipedealer.recipe.RecipeContent;

/**
 * Decides whether a cascade step succeeded: every candidate has a title, ingredients and steps, and the extractor
 * reported no problem (schema violation, {@code max_tokens}, refusal, no recipe found). The heuristic needs at least
 * {@link #HEURISTIC_MIN_ITEMS} ingredients and steps (user, 2026-12-01: a recipe with one ingredient or one step is a
 * misread – even tea takes water and tea), so a partial result goes on to the LLM; an LLM result needs one of each.
 */
public final class ExtractionValidator {

    public static final int HEURISTIC_MIN_ITEMS = 2;

    private ExtractionValidator() {
    }

    /** @return validation errors; empty when the result is valid */
    public static List<String> validate(ExtractionResult result, List<StoredCandidate> candidates) {
        return validate(result, candidates, 1);
    }

    /**
     * @param minItems ingredients and steps each candidate needs; fewer (but some) is {@code too_few_ingredients} /
     *                 {@code too_few_steps}
     * @return validation errors; empty when the result is valid
     */
    public static List<String> validate(ExtractionResult result, List<StoredCandidate> candidates, int minItems) {
        List<String> errors = new ArrayList<>(result.problems());
        if (candidates.isEmpty()) {
            errors.add("no_candidates");
        }
        for (StoredCandidate candidate : candidates) {
            String prefix = candidates.size() == 1 ? "" : candidate.index() + ":";
            if (RecipeContent.title(candidate.content()) == null) {
                errors.add(prefix + "no_title");
            }
            int ingredients = RecipeContent.ingredientLines(candidate.content()).size();
            if (ingredients == 0) {
                errors.add(prefix + "no_ingredients");
            } else if (ingredients < minItems) {
                errors.add(prefix + "too_few_ingredients");
            }
            int steps = RecipeContent.stepLines(candidate.content()).size();
            if (steps == 0) {
                errors.add(prefix + "no_steps");
            } else if (steps < minItems) {
                errors.add(prefix + "too_few_steps");
            }
        }
        return errors.stream().distinct().toList();
    }

    /** For the fallback: one point each for a title, ingredients and steps (best candidate of a run). */
    public static int score(List<StoredCandidate> candidates) {
        return candidates.stream().mapToInt(candidate -> (RecipeContent.title(candidate.content()) != null ? 1 : 0)
                + (RecipeContent.hasIngredients(candidate.content()) ? 1 : 0)
                + (RecipeContent.hasSteps(candidate.content()) ? 1 : 0)).max().orElse(0);
    }
}
