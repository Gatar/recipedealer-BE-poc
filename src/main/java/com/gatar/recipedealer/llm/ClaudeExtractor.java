package com.gatar.recipedealer.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.gatar.recipedealer.processing.Capture;
import com.gatar.recipedealer.processing.DishPhotoFinding;
import com.gatar.recipedealer.processing.ExtractionResult;
import com.gatar.recipedealer.processing.RecipeCandidate;
import com.gatar.recipedealer.processing.RecipeExtractor;

import tools.jackson.databind.node.JsonNodeFactory;

/**
 * One LLM step of the cascade: one model and a prompt version ({@link RecipePrompt#CURRENT}; comparison steps such as
 * {@code haiku:p7} use {@link RecipePrompt#DRAFT}). The version names the model and the prompt version.
 */
public class ClaudeExtractor implements RecipeExtractor {

    public static final String NAME = "claude";

    /**
     * Problem of a handwritten recipe read by a step that does not read handwriting well
     * ({@link LlmProperties.Step#handwriting()}): the answer looks complete, but words and amounts are often misread.
     */
    public static final String HANDWRITTEN = "handwritten";

    private final LlmProperties.Step step;
    private final ClaudeClient client;
    private final LlmInputBuilder inputs;
    private final DishPhotoCropper photos;
    private final RecipePrompt.Variant prompt;

    public ClaudeExtractor(LlmProperties.Step step, ClaudeClient client, LlmInputBuilder inputs, DishPhotoCropper photos) {
        this(step, RecipePrompt.CURRENT, client, inputs, photos);
    }

    public ClaudeExtractor(LlmProperties.Step step, RecipePrompt.Variant prompt, ClaudeClient client,
                           LlmInputBuilder inputs, DishPhotoCropper photos) {
        this.step = step;
        this.prompt = prompt;
        this.client = client;
        this.inputs = inputs;
        this.photos = photos;
    }

    public LlmProperties.Step step() {
        return step;
    }

    public String promptVersion() {
        return prompt.version();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String version() {
        return step.model() + "/" + prompt.version();
    }

    /** @throws LlmException when the API call fails (see {@link LlmException.Kind}) */
    @Override
    public ExtractionResult extract(Capture capture) throws Exception {
        LlmInputBuilder.Input input = inputs.build(capture, prompt.sourceKind());
        var request = new ClaudeClient.Request(step.model(), step.effort(), prompt.systemPrompt(), prompt.schema(),
                input.parts());
        ClaudeClient.Response response = client.extract(request);

        List<String> problems = new ArrayList<>();
        String stopReason = response.usage().stopReason();
        if (response.refusalCategory() != null) {
            problems.add("refusal:" + response.refusalCategory());
        } else if ("max_tokens".equals(stopReason)) {
            problems.add("max_tokens");
        } else if ("model_context_window_exceeded".equals(stopReason)) {
            problems.add("context_window_exceeded");
        }
        RecipeCandidate candidate = new RecipeCandidate(JsonNodeFactory.instance.objectNode(), Map.of());
        DishPhotoFinding dishPhoto = null;
        LlmUsage usage = response.usage();
        if (problems.isEmpty()) {
            RecipePrompt.Parsed parsed = null;
            try {
                parsed = RecipePrompt.parse(response.text());
            } catch (IllegalArgumentException e) {
                problems.add("invalid_output");
            }
            if (parsed != null) {
                candidate = new RecipeCandidate(parsed.recipe(), parsed.provenance());
                if (!parsed.recipeFound()) {
                    problems.add("no_recipe_found");
                    if (parsed.noRecipeReason() != null) {
                        problems.add("no_recipe:" + parsed.noRecipeReason());
                    }
                    if (parsed.noRecipeLink() != null && !sameAddress(parsed.noRecipeLink(),
                            capture.body().path("source").path("url").asString(""))) {
                        problems.add("no_recipe_link:" + parsed.noRecipeLink());
                    }
                } else if (parsed.handwritten() && !step.handwriting()) {
                    problems.add(HANDWRITTEN);
                }
                DishPhotoCropper.Result photo = photos.crop(capture, input.images(), parsed.dishPhoto(), step);
                dishPhoto = photo.finding();
                usage = usage.plus(photo.usage());
            }
        }
        return new ExtractionResult(List.of(candidate), usage, problems, dishPhoto);
    }

    /** The model sometimes gives the source's own address as "where the recipe is"; query and trailing slash ignored. */
    static boolean sameAddress(String a, String b) {
        return normalized(a).equals(normalized(b));
    }

    private static String normalized(String url) {
        String u = url.strip().toLowerCase(java.util.Locale.ROOT).replaceFirst("^https?://(www\\.|m\\.)?", "");
        int cut = u.indexOf('?');
        u = cut >= 0 ? u.substring(0, cut) : u;
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }
}
