package com.gatar.recipedealer.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The static part of every extraction request (system prompt and output schema) and the mapping of the model's JSON
 * to the recipe DTO of the capture contract. Changing the prompt or the schema means a new {@link #VERSION}, which is
 * part of the extractor version stored on every run.
 */
public final class RecipePrompt {

    public static final String VERSION = "p10";

    /** Provenance stage of every field the model produced; a weak stage in {@code ReviewPolicy}. */
    public static final String STAGE = "llm";

    /** Reasons for {@code recipeFound: false} (rule 13); "none" when there is a recipe. */
    public static final List<String> NO_RECIPE_REASONS = List.of("none", "only_title", "elsewhere", "incomplete", "not_food");

    /** The general rules (p5 until 2026-12-01); {@link #SYSTEM_PROMPT} changes rules 12 and 13 and adds source kinds. */
    private static final String GENERAL_RULES = """
            You extract cooking recipes for a private household recipe collection. The input is what a family member \
            saved on their phone: photos of cookbook pages or handwritten recipe cards, screenshots, PDF documents, \
            and text that the phone already read from them (OCR, PDF text, the readable text of a web page). Return \
            the recipe as JSON that follows the given schema.

            Rules:
            1. Use only what the source contains. Never add ingredients, quantities, steps, times or servings that are \
            not in the source, and never fill gaps with what a typical recipe would contain. Leave a field null or a \
            list empty when the source does not give it.
            2. Keep the language of the source exactly; most recipes are Polish. Do not translate, do not modernize \
            spelling, keep diacritics (ą, ć, ę, ł, ń, ó, ś, ź, ż). Fix only obvious OCR errors when the image shows \
            the correct text.
            3. title: the recipe's name as written in the source. If the source has no title, use a short name taken \
            from the source's own words (for example the dish named in the first sentence).
            4. language: the ISO 639-1 code of the recipe text, for example "pl" or "en".
            5. ingredientGroups: each ingredient is one string exactly as written, quantity and unit included \
            ("250 g mąki pszennej", "2 jajka", "sól do smaku"). Do not split quantity and name, do not convert units. \
            When the source groups ingredients under headings (for example "Ciasto", "Krem", "Polewa"), make one \
            group per heading with that heading as name; otherwise make one group with name null.
            6. stepGroups: each step is one string, in the source's order. Split numbered or clearly separate steps \
            into separate strings; keep a paragraph that describes one action as one step. Use groups with names \
            the same way as for ingredients. Drop step numbers ("1.", "Krok 2:") from the text.
            7. servings: text exactly as written ("4 porcje", "tortownica 24 cm"); count only when the source states \
            a number of servings or pieces, otherwise null.
            8. times: minutes, only when the source states them. prepMinutes for preparation, cookMinutes for baking \
            or cooking, totalMinutes for the total. Convert hours to minutes ("1,5 godziny" is 90).
            9. notes: the source's own tips, variants, storage advice or remarks that belong to the recipe. Leave out \
            advertising, comments, ratings, nutrition tables and navigation text of web pages.
            10. Handwriting: transcribe carefully. When a word is hard to read, write your best reading of it; do not \
            replace it with a different word that would merely make sense.
            11. When both an image and text read from it are given, the image is the authority; the text may contain \
            recognition errors and may mix in unrelated parts of the page.
            12. When the source contains several recipes, extract the main one: the one the source is about, or the \
            first complete one.
            13. Set recipeFound to false when the source contains no recipe (for example an unrelated photo or an \
            empty page) and leave all other fields empty. Never invent a recipe.
            14. Return only the extracted fields. Do not repeat the source, do not add explanations.
            15. dishPhoto: images are numbered in their labels ("Image 1", "Image 2", ...). When an image contains a \
            photograph of the prepared dish (the food itself; not text, not a list of ingredients, not a person, a \
            logo, a drawing or an advertisement), set found to true, image to that image's number, and left, top, \
            right, bottom to the edges of the photograph within that image, in thousandths of the image's width \
            (left, right) and height (top, bottom), measured from its top-left corner as the image is given (not \
            turned). Fit the box tightly around the photograph and leave out the text around it. When several \
            images show the dish, \
            choose the largest photograph. Otherwise, and when there are no images, set found to false and all \
            numbers to 0.
            16. handwritten: true when the recipe itself is written by hand (a handwritten card, letter or notebook \
            page). False for printed pages, screens, documents and text, also when somebody added handwritten remarks \
            to a printed page or when a printed font only looks like handwriting.""";

    /**
     * Byte-identical across requests: it is the cached prefix (with {@code cache_control} on it). p6 (user,
     * 2026-12-01; compared with p5 on 18 real captures): source-specific rules (social videos often only advertise a
     * dish; AI chats hold drafts before the final recipe) and a reason when there is no recipe. The input names the
     * source kind ({@link LlmInputBuilder#sourceKind}). p7 (user, 2026-12-01; compared with p6 on the 28 regression
     * cases as {@code haiku:p7}): in AI chats a later "I don't have X" removes X, and of several offered replacements
     * the first goes into the recipe (Haiku p6 kept the coconut milk of a Gemini curry). p10 (user, 2026-12-26): rule 16,
     * the {@code handwritten} flag that sends handwritten recipes on to Sonnet (p8 and p9 were experiment drafts).
     */
    public static final String SYSTEM_PROMPT = GENERAL_RULES
            .replace("""
                    12. When the source contains several recipes, extract the main one: the one the source is about, or the \
                    first complete one.""", """
                    12. When the source contains several recipes, extract the main one: the one the source is about, or the \
                    first complete one. AI chats are different, see below.""")
            .replace("""
                    13. Set recipeFound to false when the source contains no recipe (for example an unrelated photo or an \
                    empty page) and leave all other fields empty. Never invent a recipe.""", """
                    13. Set recipeFound to false when the source contains no recipe (for example an unrelated photo or an \
                    empty page) and leave all other fields empty. Never invent a recipe. A recipe is something a person \
                    can cook from: the ingredients are named, and amounts or the way of preparing go beyond one general \
                    sentence. Without a recipe, set noRecipe.reason: "only_title" (nothing but a dish's name, hashtags, \
                    greetings or calls to like and follow), "elsewhere" (the source points to the recipe somewhere else: a \
                    link, "link in bio", the comments, a longer video, an app, a book), "incomplete" (a dish or its \
                    ingredients are named, but amounts and the way of preparing are missing), "not_food" (the source is \
                    not about cooking). When the text gives an address where the recipe is (a URL to another page or \
                    video, never the address of the source itself), put it in noRecipe.link, otherwise null. \
                    With a recipe, set noRecipe.reason to "none" and noRecipe.link to null.""")
            + """


            Source kinds. The input names its kind in the line "Source kind:". Apply the rules for that kind as well.

            Social video (an Instagram, Facebook or TikTok post or a YouTube video): the text is the post's caption \
            and, when present, an automatic transcript of what is said in the video. Most people save such a post \
            from its title and picture alone, without watching it, and many posts only advertise a dish: a list of \
            products without amounts and a sentence such as "put everything in the air fryer and the magic happens" \
            is not a recipe ("incomplete"). Check carefully whether the caption and the transcript together really \
            contain a recipe. When both describe it, combine them into one recipe; the caption is usually more \
            exact about amounts, the transcript about the way of preparing. The transcript is made by a machine: \
            ignore noise such as "[Music]", and fix a misheard word only when the caption shows the right one. Leave \
            out hashtags, emoji used as decoration, greetings and calls to like, comment, follow or share. A short \
            recipe is still a recipe: "2 eggs, a slice of cheese, 8 minutes at 180 °C in the air fryer" is one.

            AI chat (a conversation shared from ChatGPT, Gemini, Claude or a similar assistant): the person often \
            worked the recipe out with the assistant, so the conversation may hold drafts, alternatives, questions \
            and changes ("without sugar", "for 6 people", "make it in the air fryer"). Extract the final version: \
            the last complete recipe the assistant gave. Earlier versions are drafts: never mix ingredients, \
            amounts or steps from different versions. Later answers often only add to that version or change part of \
            it (when to add a spice, how to roast the bones, a replaced ingredient, a new amount, "this works best: \
            one small roasted clove"): apply exactly those additions and changes to it. When the user says they do \
            not have or do not want an ingredient ("I have no coconut milk", "without gluten"), that ingredient \
            leaves the recipe: drop it from the ingredients and the steps. When the assistant offers several \
            replacements, put the first or recommended one into the recipe and the others into the notes. Changed \
            steps replace the steps they change. Turns may \
            be marked "User:" and "Assistant:"; the user's messages are requests, not recipe content, unless the \
            assistant took them over. Leave out the conversation itself, calories or nutrition per ingredient (keep \
            the ingredient, drop the numbers about it) and the assistant's offers ("Do you want a shopping list?").""";

    /**
     * Second look at the dish photo: a generous cut-out around the box of the first answer, and the whole page in
     * four orientations to pick the upright one (asked to state the rotation or the direction of the text instead,
     * Haiku and Sonnet both got sideways pages wrong; picking the readable version is recognition, not imagination).
     */
    public static final String DISH_PHOTO_PROMPT = """
            You get two things from a photographed cookbook page, recipe card or screenshot.

            First, the cut-out: a generous cut-out around a photograph of a prepared dish. It may also contain text, \
            page edges, decorations or parts of other pictures, and it may be turned sideways or upside down. Return \
            the edges of the photograph of the dish as left, top, right and bottom, in thousandths of the cut-out's \
            width (left, right) and height (top, bottom), measured from its top-left corner as it is given (do not \
            turn it). Include the whole photograph, also the part of a plate or pot that reaches the photograph's \
            edge, and leave out the text, captions and margins around it. A photograph printed with soft, faded \
            edges ends where the picture fades into the plain page. Set found to false and the edges to 0 when the \
            cut-out contains no photograph of a dish.

            Second, the whole page four times, labelled A, B, C and D, each turned differently. Set upright to the \
            label of the version in which the text reads normally: lines run from left to right and the letters \
            stand upright.""";

    /** Labels of the page versions in the second look, in the order of the clockwise turn they show. */
    public static final List<String> PAGE_VERSIONS = List.of("A", "B", "C", "D");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private RecipePrompt() {
    }

    /** Output JSON schema; structured outputs need {@code additionalProperties: false} and every property required. */
    public static Map<String, Object> schema() {
        Map<String, Object> nullableString = Map.of("type", List.of("string", "null"));
        Map<String, Object> nullableInteger = Map.of("type", List.of("integer", "null"));
        Map<String, Object> group = object(Map.of(
                "name", nullableString,
                "items", Map.of("type", "array", "items", Map.of("type", "string"))));
        Map<String, Object> groups = Map.of("type", "array", "items", Map.of("$ref", "#/$defs/group"));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("handwritten", Map.of("type", "boolean"));
        properties.put("recipeFound", Map.of("type", "boolean"));
        properties.put("title", nullableString);
        properties.put("language", nullableString);
        properties.put("servings", object(Map.of("text", nullableString, "count", nullableInteger)));
        properties.put("times", object(Map.of(
                "prepMinutes", nullableInteger, "cookMinutes", nullableInteger, "totalMinutes", nullableInteger)));
        properties.put("ingredientGroups", groups);
        properties.put("stepGroups", groups);
        properties.put("notes", Map.of("type", "array", "items", Map.of("type", "string")));
        Map<String, Object> integer = Map.of("type", "integer");
        Map<String, Object> dishPhoto = new LinkedHashMap<>();
        dishPhoto.put("found", Map.of("type", "boolean"));
        dishPhoto.put("image", integer);
        dishPhoto.put("left", integer);
        dishPhoto.put("top", integer);
        dishPhoto.put("right", integer);
        dishPhoto.put("bottom", integer);
        properties.put("dishPhoto", object(dishPhoto));
        Map<String, Object> noRecipe = new LinkedHashMap<>();
        noRecipe.put("reason", Map.of("type", "string", "enum", NO_RECIPE_REASONS));
        noRecipe.put("link", Map.of("type", List.of("string", "null")));
        properties.put("noRecipe", object(noRecipe));

        Map<String, Object> schema = new LinkedHashMap<>(object(properties));
        schema.put("$defs", Map.of("group", group));
        return schema;
    }

    /** A prompt version: what the extractor sends and whether the input names the source kind. */
    public record Variant(String version, String systemPrompt, Map<String, Object> schema, boolean sourceKind) {
    }

    public static final Variant CURRENT = new Variant(VERSION, SYSTEM_PROMPT, schema(), true);

    /**
     * The next prompt version while it is compared on real captures (comparison steps such as {@code haiku:p7}),
     * null when there is none.
     */
    public static final Variant DRAFT = null;

    /** Output schema of {@link #DISH_PHOTO_PROMPT}. */
    public static Map<String, Object> dishPhotoSchema() {
        Map<String, Object> integer = Map.of("type", "integer");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("found", Map.of("type", "boolean"));
        properties.put("left", integer);
        properties.put("top", integer);
        properties.put("right", integer);
        properties.put("bottom", integer);
        properties.put("upright", Map.of("type", "string", "enum", PAGE_VERSIONS));
        return object(properties);
    }

    private static Map<String, Object> object(Map<String, Object> properties) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("type", "object");
        object.put("properties", properties);
        object.put("required", List.copyOf(properties.keySet()));
        object.put("additionalProperties", false);
        return object;
    }

    /**
     * @param handwritten the recipe is written by hand (rule 16); false for a prompt without it
     * @param recipe     the recipe DTO (only fields the model filled)
     * @param provenance {@link #STAGE} for every filled field
     * @param dishPhoto  where the dish photo is, null when the model found none (or gave an impossible box)
     * @param noRecipeReason why there is no recipe ({@link #NO_RECIPE_REASONS} without "none"), null otherwise or
     *                       for a prompt without it
     * @param noRecipeLink   the address of the recipe the source points to, if any
     */
    public record Parsed(boolean recipeFound, boolean handwritten, ObjectNode recipe, Map<String, String> provenance, DishPhoto dishPhoto,
                         String noRecipeReason, String noRecipeLink) {
    }

    /** Box of the dish photo in image {@code image}, edges in thousandths of the image's width and height. */
    public record DishPhoto(int image, Box box) {
    }

    /**
     * The answer to {@link #DISH_PHOTO_PROMPT}.
     *
     * @param box      in thousandths of the cut-out, null when the model found no dish photo in it
     * @param rotation degrees clockwise that turn the page upright (the chosen page version)
     */
    public record SecondLook(Box box, int rotation) {
    }

    /** Edges in thousandths of an image's width (left, right) and height (top, bottom). */
    public record Box(int left, int top, int right, int bottom) {
    }

    /** @throws IllegalArgumentException if the text is not a JSON object */
    public static Parsed parse(String text) {
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("output is not valid JSON", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("output is not a JSON object");
        }
        ObjectNode recipe = JsonNodeFactory.instance.objectNode();
        Map<String, String> provenance = new LinkedHashMap<>();
        boolean found = root.path("recipeFound").asBoolean(true);

        String title = text(root.get("title"));
        if (title != null) {
            recipe.put("title", title);
            provenance.put("title", STAGE);
        }
        String language = text(root.get("language"));
        if (language != null) {
            recipe.put("language", language);
            provenance.put("language", STAGE);
        }
        JsonNode servings = root.path("servings");
        String servingsText = text(servings.get("text"));
        Integer count = bounded(servings.get("count"), 1, 1000);
        if (servingsText != null || count != null) {
            ObjectNode node = recipe.putObject("servings");
            node.put("text", servingsText != null ? servingsText : String.valueOf(count));
            node.put("count", count);
            provenance.put("servings", STAGE);
        }
        JsonNode times = root.path("times");
        ObjectNode timesNode = JsonNodeFactory.instance.objectNode();
        for (String field : List.of("prepMinutes", "cookMinutes", "totalMinutes")) {
            Integer minutes = bounded(times.get(field), 0, 7 * 24 * 60);
            if (minutes != null) {
                timesNode.put(field, minutes);
                provenance.put(field, STAGE);
            }
        }
        if (!timesNode.isEmpty()) {
            recipe.set("times", timesNode);
        }
        if (groups(root.get("ingredientGroups"), recipe.putArray("ingredientGroups"))) {
            provenance.put("ingredients", STAGE);
        }
        if (groups(root.get("stepGroups"), recipe.putArray("stepGroups"))) {
            provenance.put("steps", STAGE);
        }
        List<String> notes = strings(root.get("notes"));
        if (!notes.isEmpty()) {
            ArrayNode notesNode = recipe.putArray("notes");
            notes.forEach(notesNode::add);
            provenance.put("notes", STAGE);
        }
        String reason = text(root.path("noRecipe").get("reason"));
        if (reason != null && (reason.equals("none") || !NO_RECIPE_REASONS.contains(reason))) {
            reason = null;
        }
        return new Parsed(found, root.path("handwritten").asBoolean(false), recipe, provenance, dishPhoto(root.path("dishPhoto")), reason,
                text(root.path("noRecipe").get("link")));
    }

    private static DishPhoto dishPhoto(JsonNode node) {
        if (!node.path("found").asBoolean(false)) {
            return null;
        }
        Integer image = bounded(node.get("image"), 1, Integer.MAX_VALUE);
        Box box = box(node);
        if (image == null || box == null) {
            return null;
        }
        return new DishPhoto(image, box);
    }

    /** A plausible box from the edges in {@code node}, else null. */
    private static Box box(JsonNode node) {
        Integer left = bounded(node.get("left"), 0, 1000);
        Integer top = bounded(node.get("top"), 0, 1000);
        Integer right = bounded(node.get("right"), 0, 1000);
        Integer bottom = bounded(node.get("bottom"), 0, 1000);
        if (left == null || top == null || right == null || bottom == null || left >= right || top >= bottom) {
            return null;
        }
        return new Box(left, top, right, bottom);
    }

    /** @throws IllegalArgumentException if the output is not JSON or the box is impossible */
    public static SecondLook parseSecondLook(String text) {
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("output is not valid JSON", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("output is not a JSON object");
        }
        int version = PAGE_VERSIONS.indexOf(root.path("upright").asString(""));
        int rotation = version < 0 ? 0 : version * 90;
        if (!root.path("found").asBoolean(false)) {
            return new SecondLook(null, rotation);
        }
        Box box = box(root);
        if (box == null) {
            throw new IllegalArgumentException("impossible box");
        }
        return new SecondLook(box, rotation);
    }

    /** Copies non-empty groups (blank items dropped); returns whether any item was copied. */
    private static boolean groups(JsonNode source, ArrayNode target) {
        boolean any = false;
        if (source == null || !source.isArray()) {
            return false;
        }
        for (JsonNode group : source) {
            List<String> items = strings(group.get("items"));
            if (items.isEmpty()) {
                continue;
            }
            ObjectNode node = target.addObject();
            node.put("name", text(group.get("name")));
            ArrayNode itemsNode = node.putArray("items");
            items.forEach(itemsNode::add);
            any = true;
        }
        return any;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                String value = text(item);
                if (value != null) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static String text(JsonNode node) {
        return node == null || !node.isString() || node.asString().isBlank() ? null : node.asString().strip();
    }

    /** Values outside a plausible range are dropped rather than failing the run. */
    private static Integer bounded(JsonNode node, int min, int max) {
        if (node == null || !node.isIntegralNumber()) {
            return null;
        }
        long value = node.asLong();
        return value < min || value > max ? null : (int) value;
    }
}
