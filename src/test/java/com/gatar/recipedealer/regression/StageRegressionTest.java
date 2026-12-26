package com.gatar.recipedealer.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.gatar.recipedealer.llm.RecipePrompt;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Regression run against a deployed stage server (never production): uploads every frozen capture of
 * {@code regression/cases/<id>/} into a fresh household, waits until processing ends and checks {@code expect.json}.
 * Opt-in: runs only with {@code REGRESSION_URL} set (CI job {@code regression} after the stage deploy). Costs Claude
 * calls on the stage key.
 *
 * <p>Environment: {@code REGRESSION_URL}, {@code REGRESSION_ADMIN_USER}, {@code REGRESSION_ADMIN_PASSWORD}; optional
 * {@code REGRESSION_CASES} (case filter, comma-separated ids), {@code REGRESSION_TIMEOUT_MINUTES} (default 15),
 * {@code REGRESSION_LABEL} (commit, in the household name). Writes {@code target/regression/report.md} and
 * {@code result.json}, and the report to {@code GITHUB_STEP_SUMMARY} when set.
 *
 * <p>Hard expectations fail the run; differences to {@code regression/baseline.json} are only reported. The household
 * is purged after a green run and kept after a red one (for analysis); the next run purges older regression
 * households (the admin's purge: no 30-day restore period for test data).
 */
@EnabledIfEnvironmentVariable(named = "REGRESSION_URL", matches = ".+")
class StageRegressionTest {

    static final String HOUSEHOLD_PREFIX = "regression ";
    private static final Path CASES = Path.of("regression/cases");
    private static final Path BASELINE = Path.of("regression/baseline.json");
    private static final Path TAGS = Path.of("regression/tags.json");
    private static final Path OUT = Path.of("target/regression");
    private static final List<String> STEPS = List.of("heuristic", "haiku", "sonnet");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String base = env("REGRESSION_URL", null).replaceAll("/+$", "");
    private final String adminAuth = "Basic " + Base64.getEncoder().encodeToString(
            (env("REGRESSION_ADMIN_USER", null) + ":" + env("REGRESSION_ADMIN_PASSWORD", null))
                    .getBytes(StandardCharsets.UTF_8));
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private String deviceAuth;

    @Test
    void corpusOnStage() throws Exception {
        assertThat(base).as("REGRESSION_URL must not point to production").doesNotContain("api.recipedealer.com");
        List<Case> cases = loadCases();
        assertThat(cases).as("regression cases in " + CASES).isNotEmpty();

        deleteOldHouseholds();
        String label = env("REGRESSION_LABEL", "local");
        String stamp = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        // the stage test path: a ticket for a test-domain address without a mail, then a new household like the app
        String email = "regression-" + UUID.randomUUID().toString().substring(0, 8) + "@test.recipedealer.com";
        JsonNode ticket = admin("POST", "/v1/admin/test-tickets", JSON.createObjectNode().put("email", email));
        JsonNode session = call("POST", "/v1/auth/sessions", JSON.createObjectNode()
                .put("ticket", ticket.path("ticket").asString()).put("personName", "Regresja")
                .put("householdName", HOUSEHOLD_PREFIX + stamp + " " + label)
                .put("deviceName", "regression runner").put("deviceModel", "CI"), adminAuth);
        String householdId = session.path("me").path("household").path("householdId").asString();
        admin("PATCH", "/v1/admin/households/" + householdId + "/limits", (ObjectNode) regressionLimits());
        deviceAuth = "Bearer " + session.path("token").asString();
        removeSampleRecipes();
        removeStarterTags();
        seedTagCatalog();

        for (Case c : cases) {
            upload(c);
        }
        waitForAll(cases, Duration.ofMinutes(Long.parseLong(env("REGRESSION_TIMEOUT_MINUTES", "15"))));
        for (Case c : cases) {
            collect(c);
            c.failures.addAll(check(c));
            c.differences.addAll(pending(c));
        }
        compareDraft(cases, Duration.ofMinutes(10));
        JsonNode baseline = Files.exists(BASELINE) ? JSON.readTree(BASELINE.toFile()) : JSON.createObjectNode();
        for (Case c : cases) {
            c.differences.addAll(compare(c, baseline.path(c.id)));
        }
        writeReport(cases, householdId);

        List<String> failed = cases.stream().filter(c -> !c.failures.isEmpty())
                .map(c -> c.id + ": " + String.join("; ", c.failures)).toList();
        if (failed.isEmpty()) {
            admin("POST", "/v1/admin/households/" + householdId + "/purge", null);
        }
        assertThat(failed).as("failed regression cases (household " + householdId + " kept)").isEmpty();
    }

    /**
     * A new household starts with the sample pack; cases would find those recipes as similar ones (a szarlotka) and
     * wait for a decision, so the run household drops them first.
     */
    private void removeSampleRecipes() throws IOException, InterruptedException {
        for (JsonNode item : call("GET", "/v1/recipes?limit=500", null, deviceAuth).path("items")) {
            if (!item.path("sample").asBoolean(false)) {
                continue;
            }
            String recipeId = item.path("recipeId").asString();
            String lockId = call("POST", "/v1/recipes/" + recipeId + "/lock", null, deviceAuth).path("lockId").asString();
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/recipes/" + recipeId))
                    .timeout(Duration.ofSeconds(60)).header("Authorization", deviceAuth).header("Lock-Id", lockId)
                    .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 204) {
                throw new IllegalStateException("DELETE sample recipe: HTTP " + response.statusCode() + " " + response.body());
            }
        }
    }

    /** The cases expect the ids of {@code regression/tags.json}; the starter tags would compete with them. */
    private void removeStarterTags() throws IOException, InterruptedException {
        for (JsonNode category : call("GET", "/v1/tags", null, deviceAuth).path("categories")) {
            call("DELETE", "/v1/tags/categories/" + category.path("name").asString(), null, deviceAuth);
        }
    }

    /** Automatic tagging only uses catalog tags. */
    private void seedTagCatalog() throws IOException, InterruptedException {
        for (JsonNode category : JSON.readTree(TAGS.toFile()).path("categories")) {
            String name = category.path("name").asString();
            call("POST", "/v1/tags/categories", JSON.createObjectNode().put("name", name)
                    .put("title", category.path("title").asString()), deviceAuth);
            for (JsonNode tag : category.path("tags")) {
                call("POST", "/v1/tags/categories/" + name + "/tags", JSON.createObjectNode()
                        .put("name", tag.path("name").asString()).put("title", tag.path("title").asString()), deviceAuth);
            }
        }
    }

    // --- cases ---

    static final class Case {
        final String id;
        final Path dir;
        final JsonNode expect;
        final UUID captureId = UUID.randomUUID();
        JsonNode capture;
        JsonNode recipe;
        JsonNode stats;
        String lastStep;
        double costUsd;
        boolean decidedNew;
        JsonNode draftRun;
        JsonNode draftRecipe;
        final List<String> failures = new ArrayList<>();
        final List<String> differences = new ArrayList<>();

        Case(String id, Path dir, JsonNode expect) {
            this.id = id;
            this.dir = dir;
            this.expect = expect;
        }
    }

    private static List<Case> loadCases() throws IOException {
        String filter = env("REGRESSION_CASES", "");
        List<String> only = filter.isBlank() ? List.of() : List.of(filter.split("\\s*,\\s*"));
        try (Stream<Path> dirs = Files.list(CASES)) {
            List<Case> cases = new ArrayList<>();
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                String id = dir.getFileName().toString();
                if (only.isEmpty() || only.contains(id)) {
                    cases.add(new Case(id, dir, JSON.readTree(dir.resolve("expect.json").toFile())));
                }
            }
            return cases;
        }
    }

    private void upload(Case c) throws IOException, InterruptedException {
        ObjectNode capture = (ObjectNode) JSON.readTree(c.dir.resolve("capture.json").toFile());
        capture.put("captureId", c.captureId.toString());
        capture.put("capturedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        String boundary = "regression-" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        part(body, boundary, "capture", null, "application/json", JSON.writeValueAsBytes(capture));
        for (JsonNode attachment : capture.path("attachments")) {
            String name = attachment.path("name").asString();
            part(body, boundary, name, name, attachment.path("mimeType").asString("application/octet-stream"),
                    Files.readAllBytes(c.dir.resolve("attachments").resolve(name)));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "/v1/captures/" + c.captureId))
                .timeout(Duration.ofMinutes(2)).header("Authorization", deviceAuth)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
        String translateTo = c.expect.path("translateTo").asString("");
        if (!translateTo.isBlank()) {
            request.header("Translate-To", translateTo);
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            c.failures.add("upload: HTTP " + response.statusCode() + " " + response.body());
        }
    }

    private static void part(ByteArrayOutputStream body, String boundary, String name, String fileName, String type,
            byte[] content) throws IOException {
        String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\""
                + (fileName == null ? "" : "; filename=\"" + fileName + "\"") + "\r\nContent-Type: " + type
                + "\r\n\r\n";
        body.write(header.getBytes(StandardCharsets.UTF_8));
        body.write(content);
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private void waitForAll(List<Case> cases, Duration timeout) throws IOException, InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (true) {
            boolean pending = false;
            for (Case c : cases) {
                if (!c.failures.isEmpty() && c.capture == null) {
                    continue; // upload failed
                }
                c.capture = device("GET", "/v1/captures/" + c.captureId);
                String status = c.capture.path("status").asString();
                pending |= status.equals("accepted") || status.equals("processing");
                if (status.equals("needs_decision") && !c.decidedNew
                        && c.expect.path("outcome").asString("recipe").equals("recipe")) {
                    decideNew(c);
                    pending = true;
                }
            }
            if (!pending) {
                return;
            }
            if (Instant.now().isAfter(deadline)) {
                cases.stream().filter(c -> c.capture != null
                                && List.of("accepted", "processing").contains(c.capture.path("status").asString()))
                        .forEach(c -> c.failures.add("still " + c.capture.path("status").asString() + " after "
                                + timeout.toMinutes() + " min"));
                return;
            }
            Thread.sleep(5000);
        }
    }

    /**
     * Cases share one household, so a case can find the recipe of another one (two bigos recipes) and wait for a
     * decision. The test decides NEW like the user would; the report notes it.
     */
    private void decideNew(Case c) throws IOException, InterruptedException {
        c.decidedNew = true;
        c.differences.add("decided NEW: similar recipe already in the run household");
        for (int i = 0; i < c.capture.path("candidates").size(); i++) {
            if (!c.capture.path("candidates").path(i).has("resolution")) {
                call("PUT", "/v1/captures/" + c.captureId + "/extracted/" + i + "/resolution",
                        JSON.createObjectNode().put("action", "NEW"), deviceAuth);
            }
        }
    }

    private void collect(Case c) throws IOException, InterruptedException {
        if (c.capture == null) {
            return;
        }
        JsonNode recipes = c.capture.path("recipes");
        if (recipes.isArray() && !recipes.isEmpty()) {
            String recipeId = recipes.get(0).path("recipeId").asString();
            c.recipe = device("GET", "/v1/recipes/" + recipeId);
            c.stats = device("GET", "/v1/recipes/" + recipeId + "/extraction-stats");
            c.costUsd = c.stats.path("totals").path("costUsd").asDouble(0);
            for (JsonNode run : c.stats.path("runs")) {
                String step = run.path("step").asString();
                if (run.path("captureId").asString().equals(c.captureId.toString()) && STEPS.contains(step)
                        && run.path("applied").asBoolean(false)) {
                    c.lastStep = step;
                }
            }
        }
    }

    // --- expectations ---

    static List<String> check(Case c) {
        List<String> failures = new ArrayList<>();
        JsonNode e = c.expect;
        JsonNode view = c.capture;
        if (view == null) {
            return failures;
        }
        String status = view.path("status").asString();
        String reason = view.path("reason").asString("");
        String outcome = e.path("outcome").asString("recipe");
        switch (outcome) {
            case "recipe" -> {
                if (!status.equals("done") || c.recipe == null) {
                    failures.add("expected a recipe, got " + status + (reason.isBlank() ? "" : " " + reason));
                }
            }
            case "no_recipe" -> {
                if (!reason.equals("AWAITING_EXTRACTION")) {
                    failures.add("expected no recipe (AWAITING_EXTRACTION), got " + status + " " + reason);
                }
                String expectedReason = e.path("noRecipeReason").asString("");
                if (!expectedReason.isBlank() && !expectedReason.equals(view.path("noRecipeReason").asString(""))) {
                    failures.add("noRecipeReason " + expectedReason + " expected, got "
                            + view.path("noRecipeReason").asString("none"));
                }
            }
            case "needs_decision" -> {
                if (!status.equals("needs_decision")) {
                    failures.add("expected needs_decision, got " + status);
                }
            }
            default -> failures.add("unknown outcome in expect.json: " + outcome);
        }
        JsonNode candidate = view.path("candidates").path(0);
        String title = c.recipe != null ? c.recipe.path("recipe").path("title").asString("")
                : candidate.path("title").asString("");
        JsonNode lastStep = e.path("lastStep");
        if (!lastStep.isMissingNode() && outcome.equals("recipe")) {
            String actual = c.lastStep;
            if (lastStep.has("equals") && !lastStep.path("equals").asString().equals(actual)) {
                failures.add("last step " + lastStep.path("equals").asString() + " expected, got " + actual);
            }
            if (lastStep.has("max") && (actual == null
                    || STEPS.indexOf(actual) > STEPS.indexOf(lastStep.path("max").asString()))) {
                failures.add("last step at most " + lastStep.path("max").asString() + " expected, got " + actual);
            }
        }
        JsonNode words = e.path("title").path("containsAny");
        if (words.isArray() && !words.isEmpty()) {
            String lower = title.toLowerCase(Locale.ROOT);
            boolean found = false;
            for (JsonNode word : words) {
                found |= lower.contains(word.asString().toLowerCase(Locale.ROOT));
            }
            if (!found) {
                failures.add("title \"" + title + "\" contains none of " + words);
            }
        }
        range(failures, "ingredients", e.path("ingredients"), ingredients(c));
        range(failures, "steps", e.path("steps"), steps(c));
        JsonNode needsReview = c.recipe != null ? c.recipe.path("needsReview") : candidate.path("needsReview");
        if (e.has("needsReview") && !needsReview.isMissingNode()
                && e.path("needsReview").asBoolean() != needsReview.asBoolean()) {
            failures.add("needsReview " + e.path("needsReview").asBoolean() + " expected");
        }
        if (c.recipe != null) {
            if (e.has("photo") && e.path("photo").asBoolean() == c.recipe.path("thumbnailBlob").isNull()) {
                failures.add(e.path("photo").asBoolean() ? "photo expected, none" : "no photo expected, got one");
            }
            if (e.has("language")) {
                String language = c.recipe.path("recipe").path("language").asString("");
                if (!e.path("language").asString().equals(language)) {
                    failures.add("language " + e.path("language").asString() + " expected, got " + language);
                }
            }
            failures.addAll(excluded(c.recipe.path("recipe"), e.path("ingredientsExclude")));
            failures.addAll(missing(c.recipe.path("recipe"), e.path("ingredientsContain")));
            int tags = c.recipe.path("tags").size();
            if (e.path("tags").has("min") && tags < e.path("tags").path("min").asInt()) {
                failures.add("at least " + e.path("tags").path("min").asInt() + " tags expected, got " + tags);
            }
        }
        if (e.has("maxCostUsd") && c.costUsd > e.path("maxCostUsd").asDouble()) {
            failures.add(String.format(Locale.ROOT, "cost $%.4f over $%.4f", c.costUsd, e.path("maxCostUsd").asDouble()));
        }
        return failures;
    }

    /** A later change in an AI chat ("no coconut milk") must leave the ingredient out: lines with an excluded word. */
    static List<String> excluded(JsonNode recipe, JsonNode words) {
        List<String> found = new ArrayList<>();
        for (JsonNode word : words) {
            String lower = word.asString().toLowerCase(Locale.ROOT);
            for (JsonNode group : recipe.path("ingredientGroups")) {
                for (JsonNode item : group.path("items")) {
                    if (item.asString("").toLowerCase(Locale.ROOT).contains(lower)) {
                        found.add("ingredient \"" + item.asString() + "\" contains excluded \"" + word.asString() + "\"");
                    }
                }
            }
        }
        return found;
    }

    /** One failure per word that no ingredient line contains (case-insensitive): what a misread recipe loses. */
    static List<String> missing(JsonNode recipe, JsonNode words) {
        List<String> lines = new ArrayList<>();
        recipe.path("ingredientGroups").forEach(group -> group.path("items")
                .forEach(item -> lines.add(item.asString("").toLowerCase(Locale.ROOT))));
        List<String> failures = new ArrayList<>();
        for (JsonNode word : words) {
            String wanted = word.asString().toLowerCase(Locale.ROOT);
            if (lines.stream().noneMatch(line -> line.contains(wanted))) {
                failures.add("no ingredient contains \"" + word.asString() + "\"");
            }
        }
        return failures;
    }

    /** Known gaps (`pending` in expect.json, e.g. a prompt that does not handle it yet): reported, never failures. */
    static List<String> pending(Case c) {
        JsonNode words = c.expect.path("pending").path("ingredientsExclude");
        if (c.recipe == null || words.isEmpty()) {
            return List.of();
        }
        return excluded(c.recipe.path("recipe"), words).stream().map(f -> "pending: " + f).toList();
    }

    /** Excluded words of a case, its pending ones included (the draft prompt is checked against both). */
    private static JsonNode allExcluded(Case c) {
        var all = JSON.createArrayNode();
        c.expect.path("ingredientsExclude").forEach(all::add);
        c.expect.path("pending").path("ingredientsExclude").forEach(all::add);
        return all;
    }

    private static int lines(JsonNode recipe, String groups) {
        int n = 0;
        for (JsonNode group : recipe.path(groups)) {
            n += group.path("items").size();
        }
        return n;
    }

    // --- draft prompt ---

    /**
     * While a next prompt is tried ({@link RecipePrompt#DRAFT}), every case also runs it on Haiku as an admin
     * comparison: never applied, reported next to the pipeline's result, never a failure.
     */
    private void compareDraft(List<Case> cases, Duration timeout) throws IOException, InterruptedException {
        List<Case> ran = cases.stream().filter(c -> c.capture != null).toList();
        if (RecipePrompt.DRAFT == null || ran.isEmpty()) {
            return;
        }
        String version = RecipePrompt.DRAFT.version();
        ObjectNode body = JSON.createObjectNode();
        ran.forEach(c -> body.withArray("captureIds").add(c.captureId.toString()));
        body.putArray("steps").add("haiku:" + version);
        admin("POST", "/v1/admin/llm-comparisons", body);
        String ids = String.join(",", ran.stream().map(c -> c.captureId.toString()).toList());
        Instant deadline = Instant.now().plus(timeout);
        while (true) {
            boolean pending = false;
            for (JsonNode capture : admin("GET", "/v1/admin/llm-comparisons?captureIds=" + ids, null)) {
                Case c = ran.stream().filter(x -> x.captureId.toString().equals(capture.path("captureId").asString()))
                        .findFirst().orElseThrow();
                for (JsonNode r : capture.path("runs")) {
                    JsonNode run = r.path("run");
                    if (run.path("purpose").asString().equals("comparison")
                            && run.path("extractorVersion").asString("").endsWith("/" + version)) {
                        c.draftRun = run;
                        c.draftRecipe = r.path("candidates").path(0);
                    }
                }
                pending |= c.draftRun == null || c.draftRun.path("status").asString().equals("running");
            }
            if (!pending || Instant.now().isAfter(deadline)) {
                return;
            }
            Thread.sleep(5000);
        }
    }

    @SuppressWarnings("unchecked")
    private static void draftReport(List<Case> cases, StringBuilder md, ObjectNode result) {
        if (RecipePrompt.DRAFT == null) {
            return;
        }
        md.append("\n### Draft prompt ").append(RecipePrompt.DRAFT.version()).append(" (Haiku comparison runs, never "
                + "applied, reported only)\n\n| Case | Now: step, title | Draft | Draft title | Ingr. / steps | "
                + "Excluded ingredients | Cost |\n|---|---|---|---|---|---|---|\n");
        double total = 0;
        for (Case c : cases) {
            Map<String, Object> d = new LinkedHashMap<>();
            JsonNode recipe = c.draftRecipe == null ? JSON.createObjectNode() : c.draftRecipe;
            d.put("status", c.draftRun == null ? "missing" : c.draftRun.path("status").asString(""));
            d.put("title", recipe.path("title").asString(""));
            d.put("ingredients", lines(recipe, "ingredientGroups"));
            d.put("steps", lines(recipe, "stepGroups"));
            d.put("excluded", excluded(recipe, allExcluded(c)));
            double cost = c.draftRun == null ? 0 : c.draftRun.path("costUsd").asDouble(0);
            d.put("costUsd", cost);
            total += cost;
            ((ObjectNode) result.path(c.id)).set("draft", JSON.valueToTree(d));
            String now = c.recipe == null ? "" : c.lastStep + ", " + c.recipe.path("recipe").path("title").asString("");
            md.append("| ").append(c.id).append(" | ").append(now.replace("|", "\\|")).append(" | ")
                    .append(d.get("status")).append(" | ").append(d.get("title").toString().replace("|", "\\|"))
                    .append(" | ").append(d.get("ingredients")).append(" / ").append(d.get("steps")).append(" | ")
                    .append(String.join("<br>", (List<String>) d.get("excluded")).replace("|", "\\|")).append(" | ")
                    .append(String.format(Locale.ROOT, "$%.4f", cost)).append(" |\n");
        }
        md.append(String.format(Locale.ROOT, "%nDraft cost $%.4f.%n", total));
    }

    /** Ingredient lines of the recipe (done) or the first candidate (needs_decision); null when there is neither. */
    static Integer ingredients(Case c) {
        return count(c, "ingredientGroups", "ingredientCount");
    }

    static Integer steps(Case c) {
        return count(c, "stepGroups", "stepCount");
    }

    private static Integer count(Case c, String groups, String candidateField) {
        if (c.recipe != null) {
            int n = 0;
            for (JsonNode group : c.recipe.path("recipe").path(groups)) {
                n += group.path("items").size();
            }
            return n;
        }
        JsonNode candidate = c.capture == null ? null : c.capture.path("candidates").path(0);
        return candidate == null || !candidate.has(candidateField) ? null : candidate.path(candidateField).asInt();
    }

    private static void range(List<String> failures, String what, JsonNode expected, Integer actual) {
        if (expected.isMissingNode()) {
            return;
        }
        if (actual == null) {
            failures.add(what + ": no recipe or candidate");
            return;
        }
        int value = actual;
        if (expected.has("min") && value < expected.path("min").asInt()
                || expected.has("max") && value > expected.path("max").asInt()) {
            failures.add(what + " " + value + " outside " + expected.path("min").asString("…") + "–"
                    + expected.path("max").asString("…"));
        }
    }

    // --- report ---

    private static Map<String, Object> summary(Case c) {
        Map<String, Object> s = new LinkedHashMap<>();
        JsonNode view = c.capture == null ? JSON.createObjectNode() : c.capture;
        JsonNode candidate = view.path("candidates").path(0);
        s.put("status", view.path("status").asString(""));
        s.put("reason", view.path("reason").asString(""));
        s.put("noRecipeReason", view.path("noRecipeReason").asString(""));
        s.put("title", c.recipe != null ? c.recipe.path("recipe").path("title").asString("")
                : candidate.path("title").asString(""));
        Integer ingredients = ingredients(c);
        Integer steps = steps(c);
        s.put("ingredients", ingredients == null ? 0 : ingredients);
        s.put("steps", steps == null ? 0 : steps);
        s.put("lastStep", c.lastStep == null ? "" : c.lastStep);
        s.put("tags", c.recipe == null ? List.of() : JSON.convertValue(c.recipe.path("tags"), List.class));
        s.put("costUsd", c.costUsd);
        return s;
    }

    static List<String> compare(Case c, JsonNode before) {
        List<String> differences = new ArrayList<>();
        if (before.isMissingNode() || before.isEmpty()) {
            return differences;
        }
        Map<String, Object> now = summary(c);
        for (String key : List.of("status", "reason", "noRecipeReason", "title", "ingredients", "steps", "lastStep")) {
            String was = before.path(key).asString("");
            String is = String.valueOf(now.get(key));
            if (!was.equals(is)) {
                differences.add(key + ": " + was + " → " + is);
            }
        }
        double cost = before.path("costUsd").asDouble(0);
        if (cost > 0 && c.costUsd > 2 * cost) {
            differences.add(String.format(Locale.ROOT, "cost $%.4f → $%.4f", cost, c.costUsd));
        }
        return differences;
    }

    private static void writeReport(List<Case> cases, String householdId) throws IOException {
        Files.createDirectories(OUT);
        ObjectNode result = JSON.createObjectNode();
        StringBuilder md = new StringBuilder("## Stage regression\n\n| Case | Result | Outcome | Step | Ingr. / steps "
                + "| Cost | Failures and differences |\n|---|---|---|---|---|---|---|\n");
        double total = 0;
        int passed = 0;
        for (Case c : cases) {
            Map<String, Object> s = summary(c);
            result.set(c.id, JSON.valueToTree(s));
            total += c.costUsd;
            boolean ok = c.failures.isEmpty();
            passed += ok ? 1 : 0;
            List<String> notes = new ArrayList<>(c.failures);
            c.differences.forEach(d -> notes.add("_" + d + "_"));
            md.append("| ").append(c.id).append(" | ").append(ok ? "✅" : "❌").append(" | ")
                    .append(s.get("status")).append(s.get("reason").toString().isBlank() ? "" : " " + s.get("reason"))
                    .append(" | ").append(s.get("lastStep")).append(" | ").append(s.get("ingredients")).append(" / ")
                    .append(s.get("steps")).append(" | ").append(String.format(Locale.ROOT, "$%.4f", c.costUsd))
                    .append(" | ").append(String.join("<br>", notes).replace("|", "\\|")).append(" |\n");
        }
        md.append(String.format(Locale.ROOT, "%n%d of %d passed, cost $%.4f. Household %s%s.%n", passed,
                cases.size(), total, householdId, passed == cases.size() ? " deleted" : " kept for analysis"));
        draftReport(cases, md, result);
        md.append("\nItalic: differences to `regression/baseline.json` (reported only). New baseline: copy "
                + "`result.json` of an approved run to `regression/baseline.json`.\n");
        Files.writeString(OUT.resolve("report.md"), md);
        JSON.writerWithDefaultPrettyPrinter().writeValue(OUT.resolve("result.json").toFile(), result);
        String summaryFile = System.getenv("GITHUB_STEP_SUMMARY");
        if (summaryFile != null && !summaryFile.isBlank()) {
            Files.writeString(Path.of(summaryFile), md, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        System.out.println(md);
    }

    // --- HTTP ---

    /** No recipe or AI limits for the run's household (every case is read by AI); a cost fuse of 10 USD. */
    private static JsonNode regressionLimits() {
        ObjectNode limits = JSON.createObjectNode();
        for (String limit : List.of("recipes", "aiTotal", "aiMonthly", "capturesPerDay", "aiMissesPerDay")) {
            limits.putObject(limit).putNull("value");
        }
        limits.putObject("llmBudgetUsd").put("value", 10);
        return limits;
    }

    /** Deletes regression households of earlier runs (kept after a red run). */
    private void deleteOldHouseholds() throws IOException, InterruptedException {
        JsonNode households = admin("GET", "/v1/admin/households", null);
        for (JsonNode h : households) {
            if (h.path("name").asString("").startsWith(HOUSEHOLD_PREFIX)) {
                admin("POST", "/v1/admin/households/" + h.path("householdId").asString() + "/purge", null);
            }
        }
    }

    private JsonNode admin(String method, String path, ObjectNode body) throws IOException, InterruptedException {
        return call(method, path, body, adminAuth);
    }

    private JsonNode device(String method, String path) throws IOException, InterruptedException {
        return call(method, path, null, deviceAuth);
    }

    private JsonNode call(String method, String path, ObjectNode body, String auth)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60))
                .header("Authorization", auth).header("Accept", "application/json");
        if (body != null) {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IllegalStateException(method + " " + path + ": HTTP " + response.statusCode() + " "
                    + response.body());
        }
        return response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            if (fallback == null) {
                throw new IllegalStateException(name + " is not set");
            }
            return fallback;
        }
        return value;
    }
}
