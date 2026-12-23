package com.gatar.recipedealer.dishimage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.blob.BlobJanitor;
import com.gatar.recipedealer.blob.BlobRef;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Images;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.llm.ClaudeClient;
import com.gatar.recipedealer.llm.LlmException;
import com.gatar.recipedealer.llm.LlmPricing;
import com.gatar.recipedealer.plan.Alarms;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.recipe.RecipeRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Default dish images (docs/dish-images.md in the meta-repo). Each round, in order:
 * <ol>
 * <li>sample recipes whose title is still the pack's get the catalog's fixed key (no Claude call);</li>
 * <li>live recipes without any photo are named: Claude Haiku turns title, ingredients and first step into a generic
 * English dish key, reusing an existing key for the same dish ({@link DishPrompts#NAME_VERSION}); a key nobody has
 * yet becomes a {@code pending} image;</li>
 * <li>pending images get a description written from the key alone ({@link DishPrompts#DESCRIBE_VERSION}) and a FLUX
 * sketch; every recipe with that key shows it at once.</li>
 * </ol>
 * Everything is system cost (never a household's LLM budget), bounded by a global fuse per Polish day and month and
 * by per-household limits of namings and new keys. Only the key and the key's description ever leave for FLUX.
 */
@Service
public class DishImageService {

    private static final Logger log = LoggerFactory.getLogger(DishImageService.class);

    public static final String ALARM_PAUSED = "dish_images_paused";
    static final String DAY_START =
            "(date_trunc('day', now() AT TIME ZONE 'Europe/Warsaw') AT TIME ZONE 'Europe/Warsaw')";
    private static final int MAX_NAMING_FAILURES = 3;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final DishImageProperties properties;
    private final ClaudeClient claude;
    private final LlmPricing pricing;
    private final BflClient bfl;
    private final BlobStore blobs;
    private final BlobJanitor janitor;
    private final RecipeRepository recipes;
    private final DishCatalog catalog;
    private final Alarms alarms;
    private final JsonMapper json;

    public DishImageService(JdbcClient jdbc, TransactionTemplate tx, DishImageProperties properties, ClaudeClient claude,
                            LlmPricing pricing, BflClient bfl, BlobStore blobs, BlobJanitor janitor,
                            RecipeRepository recipes, DishCatalog catalog, Alarms alarms, JsonMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.properties = properties;
        this.claude = claude;
        this.pricing = pricing;
        this.bfl = bfl;
        this.blobs = blobs;
        this.janitor = janitor;
        this.recipes = recipes;
        this.catalog = catalog;
        this.alarms = alarms;
        this.json = json;
    }

    /** What one round did. */
    public record Round(int samples, int named, int generated) {
    }

    /** One round of all steps; nothing runs with the switch off. */
    public Round drain() {
        if (!properties.enabled()) {
            return new Round(0, 0, 0);
        }
        int samples = assignSamples();
        if (!properties.active() || paused()) {
            return new Round(samples, 0, 0);
        }
        int named = nameRecipes();
        int generated = generateImages();
        return new Round(samples, named, generated);
    }

    // ---------------------------------------------------------------- samples

    /** Sample recipes whose head title is still the pack's title get the pack's key; returns how many changed. */
    int assignSamples() {
        return assignSamples(null);
    }

    /**
     * The sketches of a new household's samples, in the founding transaction: the app syncs right after the login and
     * then hourly, so a sketch set by the next round would stay invisible until then.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void assignSamplesOf(UUID householdId) {
        if (properties.enabled()) {
            assignSamples(householdId);
        }
    }

    /** {@code householdId} null: every household. */
    private int assignSamples(UUID householdId) {
        List<Object[]> rows = jdbc.sql("""
                        SELECT r.id, r.sample_pack, r.title FROM recipe r
                        LEFT JOIN recipe_dish rd ON rd.recipe_id = r.id
                        WHERE r.sample_pack IS NOT NULL AND r.deleted_at IS NULL AND r.merged_into IS NULL
                          AND r.title IS NOT NULL AND (rd.recipe_id IS NULL OR rd.title IS DISTINCT FROM r.title)
                          AND (CAST(:household AS uuid) IS NULL OR r.household_id = :household)""")
                .param("household", householdId, java.sql.Types.OTHER)
                .query((rs, n) -> new Object[] {Jdbc.uuid(rs, "id"), rs.getString("sample_pack"), rs.getString("title")})
                .list();
        List<UUID> changed = new ArrayList<>();
        for (Object[] row : rows) {
            Optional<String> key = catalog.sampleKey((String) row[1], (String) row[2]);
            if (key.isPresent()) {
                setDish((UUID) row[0], (String) row[2], key.get(), "sample");
                changed.add((UUID) row[0]);
            }
        }
        if (!changed.isEmpty()) {
            tx.executeWithoutResult(status -> recipes.refreshThumbnailsOf(changed));
        }
        return changed.size();
    }

    // ---------------------------------------------------------------- naming

    private record Candidate(UUID recipeId, UUID householdId, String title, JsonNode content) {
    }

    /**
     * Live recipes of live households whose head has no main photo, whose thumbnail is none or a sketch, whose
     * current title was not named yet, unchanged for {@code delay} (a PDF photo or dish cut-out may still come), not
     * failing repeatedly.
     */
    int nameRecipes() {
        List<Candidate> candidates = jdbc.sql("""
                        SELECT r.id, r.household_id, r.title, h.content
                        FROM recipe r JOIN recipe_revision h ON h.id = r.head_revision_id
                             JOIN household hh ON hh.id = r.household_id
                             LEFT JOIN recipe_dish rd ON rd.recipe_id = r.id
                        WHERE r.deleted_at IS NULL AND r.merged_into IS NULL AND hh.deleted_at IS NULL
                          AND r.title IS NOT NULL AND btrim(r.title) <> ''
                          AND coalesce(trim(h.content->'images'->>0), '') = ''
                          AND (r.thumbnail_blob IS NULL
                               OR EXISTS (SELECT 1 FROM dish_image di WHERE di.blob_sha256 = r.thumbnail_blob))
                          AND (rd.recipe_id IS NULL OR rd.title IS DISTINCT FROM r.title)
                          AND h.created_at < now() - make_interval(secs => :delay)
                          AND (SELECT count(*) FROM dish_naming dn WHERE dn.recipe_id = r.id AND dn.title = r.title
                                 AND dn.status = 'failed') < :maxFailures
                          AND NOT EXISTS (SELECT 1 FROM dish_naming dn WHERE dn.recipe_id = r.id AND dn.title = r.title
                                 AND dn.status = 'failed' AND dn.created_at > now() - interval '1 hour')
                        ORDER BY h.created_at
                        LIMIT :limit""")
                .param("delay", properties.delay().toSeconds())
                .param("maxFailures", MAX_NAMING_FAILURES)
                .param("limit", properties.namingBatch())
                .query((rs, n) -> new Candidate(Jdbc.uuid(rs, "id"), Jdbc.uuid(rs, "household_id"), rs.getString("title"),
                        json.readTree(rs.getString("content"))))
                .list();
        int named = 0;
        for (Candidate candidate : candidates) {
            if (overFuse()) {
                log.info("Dish image fuse reached: naming stops for today");
                break;
            }
            if (namingsThisMonth(candidate.householdId()) >= properties.namingsPerHouseholdMonth()) {
                continue;
            }
            if (name(candidate)) {
                named++;
            }
        }
        return named;
    }

    private boolean name(Candidate candidate) {
        List<String> keys = jdbc.sql("SELECT dish_key FROM dish_image WHERE status IN ('ready', 'pending') ORDER BY dish_key")
                .query(String.class).list();
        var request = new ClaudeClient.Request(properties.namingModel(), properties.namingEffort(),
                DishPrompts.nameSystem(keys), DishPrompts.nameSchema(),
                List.of(new ClaudeClient.Text(DishPrompts.nameInput(candidate.title(), candidate.content()))));
        ClaudeClient.Response response;
        try {
            response = claude.extract(request);
        } catch (LlmException e) {
            if (e.kind() == LlmException.Kind.UNAVAILABLE) {
                return false; // no Claude key or account problem: the extraction alarm covers it, try again later
            }
            recordNaming(candidate, null, "failed", e.errorType(), e.getMessage(), null, null);
            return false;
        }
        BigDecimal cost = pricing.cost(response.usage());
        String key;
        try {
            if (response.refusalCategory() != null) {
                throw new IllegalArgumentException("refusal:" + response.refusalCategory());
            }
            if ("max_tokens".equals(response.usage().stopReason())) {
                throw new IllegalArgumentException("max_tokens");
            }
            key = DishPrompts.field(response.text(), "dishKey").map(DishPrompts::normalizeKey).orElse(null);
        } catch (IllegalArgumentException e) {
            recordNaming(candidate, null, "failed", "invalid_output", e.getMessage(), response, cost);
            return false;
        }
        String finalKey = key;
        List<UUID> refresh = new ArrayList<>();
        tx.executeWithoutResult(status -> {
            recordNaming(candidate, finalKey, "succeeded", null, null, response, cost);
            setDish(candidate.recipeId(), candidate.title(), finalKey, "naming");
            if (finalKey != null) {
                requestImage(finalKey, candidate.householdId());
            }
            refresh.add(candidate.recipeId());
            recipes.refreshThumbnailsOf(refresh);
        });
        return true;
    }

    /** A new key becomes a pending image unless the household asked for too many new keys this month. */
    private void requestImage(String key, UUID householdId) {
        boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM dish_image WHERE dish_key = :key)")
                .param("key", key).query(Boolean.class).single();
        if (exists) {
            return;
        }
        int newKeys = jdbc.sql("""
                        SELECT count(*) FROM dish_image WHERE requested_by_household = :household AND created_at >= %s"""
                        .formatted(Limits.MONTH_START))
                .param("household", householdId).query(Integer.class).single();
        if (newKeys >= properties.newKeysPerHouseholdMonth()) {
            log.info("Household {} reached its new dish key limit; {} stays without an image", householdId, key);
            return;
        }
        jdbc.sql("""
                        INSERT INTO dish_image (dish_key, status, source, model, prompt_version, requested_by_household)
                        VALUES (:key, 'pending', 'generated', :model, :prompt, :household)
                        ON CONFLICT (dish_key) DO NOTHING""")
                .param("key", key).param("model", properties.model()).param("prompt", DishPrompts.IMAGE_VERSION)
                .param("household", householdId).update();
    }

    private void setDish(UUID recipeId, String title, String key, String source) {
        jdbc.sql("""
                        INSERT INTO recipe_dish (recipe_id, title, dish_key, source) VALUES (:id, :title, :key, :source)
                        ON CONFLICT (recipe_id) DO UPDATE SET title = excluded.title, dish_key = excluded.dish_key,
                            source = excluded.source, updated_at = now()""")
                .param("id", recipeId).param("title", title).param("key", key).param("source", source).update();
    }

    private void recordNaming(Candidate candidate, String key, String status, String errorType, String error,
                              ClaudeClient.Response response, BigDecimal cost) {
        var usage = response == null ? null : response.usage();
        jdbc.sql("""
                        INSERT INTO dish_naming (id, recipe_id, household_id, title, dish_key, status, prompt_version,
                                                 error_type, error, model, input_tokens, cache_creation_input_tokens,
                                                 cache_read_input_tokens, output_tokens, latency_ms, cost_usd)
                        VALUES (:id, :recipe, :household, :title, :key, :status, :prompt, :errorType, :error, :model,
                                :input, :cacheWrite, :cacheRead, :output, :latency, :cost)""")
                .param("id", Ids.newId()).param("recipe", candidate.recipeId())
                .param("household", candidate.householdId()).param("title", candidate.title())
                .param("key", key).param("status", status).param("prompt", DishPrompts.NAME_VERSION)
                .param("errorType", errorType).param("error", truncate(error))
                .param("model", usage == null ? null : usage.model())
                .param("input", usage == null ? null : usage.inputTokens())
                .param("cacheWrite", usage == null ? null : usage.cacheCreationInputTokens())
                .param("cacheRead", usage == null ? null : usage.cacheReadInputTokens())
                .param("output", usage == null ? null : usage.outputTokens())
                .param("latency", usage == null ? null : usage.latencyMs())
                .param("cost", cost)
                .update();
    }

    private int namingsThisMonth(UUID householdId) {
        return jdbc.sql("SELECT count(*) FROM dish_naming WHERE household_id = :household AND created_at >= %s"
                        .formatted(Limits.MONTH_START))
                .param("household", householdId).query(Integer.class).single();
    }

    // ---------------------------------------------------------------- images

    private record Pending(String key, String description, long seed, int attempts, String oldBlob) {
    }

    /** Pending keys that are due, oldest first; returns how many became ready. */
    int generateImages() {
        List<Pending> due = jdbc.sql("""
                        SELECT dish_key, description, seed, attempts, blob_sha256 FROM dish_image
                        WHERE status = 'pending' AND (next_attempt_at IS NULL OR next_attempt_at <= now())
                        ORDER BY created_at LIMIT :limit""")
                .param("limit", properties.imageBatch())
                .query((rs, n) -> new Pending(rs.getString("dish_key"), rs.getString("description"), rs.getLong("seed"),
                        rs.getInt("attempts"), rs.getString("blob_sha256")))
                .list();
        int generated = 0;
        for (Pending pending : due) {
            if (overFuse()) {
                log.info("Dish image fuse reached: generation stops for today");
                break;
            }
            if (paused()) {
                break;
            }
            if (generate(pending)) {
                generated++;
            }
        }
        return generated;
    }

    private boolean generate(Pending pending) {
        String description = pending.description();
        if (description == null) {
            Optional<String> described = describe(pending);
            if (described == null) {
                return false; // failure recorded
            }
            if (described.isEmpty()) {
                finish(pending.key(), "failed", "not food or drink");
                return false;
            }
            description = described.get();
            jdbc.sql("UPDATE dish_image SET description = :description WHERE dish_key = :key")
                    .param("description", description).param("key", pending.key()).update();
        }
        BflClient.Image image;
        try {
            image = bfl.generate(new BflClient.Request(properties.model(),
                    DishPrompts.imagePrompt(pending.key(), description), properties.width(), properties.height(),
                    pending.seed()));
        } catch (BflClient.BflException e) {
            recordCost(pending.key(), "generate", properties.model(), "failed", e.getMessage(), null, null, e.credits(),
                    null);
            switch (e.kind()) {
                case UNAVAILABLE -> pause(e.getMessage());
                case MODERATED -> finish(pending.key(), "failed", "moderated: " + e.getMessage());
                case TRANSIENT, REJECTED -> retryLater(pending, e.getMessage());
            }
            return false;
        }
        byte[] webp;
        try {
            webp = Images.photo(Images.read(image.bytes()));
        } catch (IOException | RuntimeException e) {
            recordCost(pending.key(), "generate", properties.model(), "failed", "not an image: " + e, null, null,
                    image.credits(), image.latencyMs());
            retryLater(pending, "not an image: " + e);
            return false;
        }
        BlobRef blob;
        try {
            blob = blobs.put(new ByteArrayInputStream(webp));
        } catch (IOException e) {
            recordCost(pending.key(), "generate", properties.model(), "failed", "store: " + e, null, null,
                    image.credits(), image.latencyMs());
            retryLater(pending, "store: " + e);
            return false;
        }
        List<String> deleted = tx.execute(status -> {
            jdbc.sql("INSERT INTO blob (sha256, size_bytes) VALUES (:sha256, :size) ON CONFLICT (sha256) DO NOTHING")
                    .param("sha256", blob.sha256()).param("size", blob.sizeBytes()).update();
            recordCost(pending.key(), "generate", properties.model(), "succeeded", null, null, null, image.credits(),
                    image.latencyMs());
            int updated = jdbc.sql("""
                            UPDATE dish_image SET status = 'ready', source = 'generated', blob_sha256 = :sha256,
                                   media_type = :mediaType, model = :model, prompt_version = :prompt, error = NULL,
                                   next_attempt_at = NULL, attempts = attempts + 1, ready_at = now()
                            WHERE dish_key = :key AND status = 'pending'""")
                    .param("sha256", blob.sha256()).param("mediaType", Images.WEBP).param("model", properties.model())
                    .param("prompt", DishPrompts.IMAGE_VERSION).param("key", pending.key()).update();
            if (updated == 0) {
                return janitor.deleteRows(List.of(blob.sha256())); // blocked meanwhile
            }
            recipes.refreshThumbnailsOfDish(pending.key());
            return pending.oldBlob() == null || pending.oldBlob().equals(blob.sha256()) ? List.<String>of()
                    : janitor.deleteRows(List.of(pending.oldBlob()));
        });
        janitor.deleteFiles(deleted == null ? List.of() : deleted);
        return true;
    }

    /** The description written from the key alone; empty = not food; null = failed (recorded, retried later). */
    private Optional<String> describe(Pending pending) {
        var request = new ClaudeClient.Request(properties.namingModel(), properties.namingEffort(),
                DishPrompts.DESCRIBE_SYSTEM, DishPrompts.describeSchema(),
                List.of(new ClaudeClient.Text(pending.key())));
        ClaudeClient.Response response;
        try {
            response = claude.extract(request);
        } catch (LlmException e) {
            if (e.kind() != LlmException.Kind.UNAVAILABLE) {
                recordCost(pending.key(), "describe", properties.namingModel(), "failed", e.getMessage(), null, null,
                        null, null);
                retryLater(pending, "describe: " + e.getMessage());
            }
            return null;
        }
        BigDecimal cost = pricing.cost(response.usage());
        try {
            if (response.refusalCategory() != null) {
                throw new IllegalArgumentException("refusal:" + response.refusalCategory());
            }
            Optional<String> text = DishPrompts.field(response.text(), "description").map(DishPrompts::cleanDescription);
            recordCost(pending.key(), "describe", response.usage().model(), "succeeded", null,
                    response.usage().promptTokens(), response.usage().outputTokens(), null, cost,
                    response.usage().latencyMs());
            return text;
        } catch (IllegalArgumentException e) {
            recordCost(pending.key(), "describe", response.usage().model(), "failed", e.getMessage(),
                    response.usage().promptTokens(), response.usage().outputTokens(), null, cost,
                    response.usage().latencyMs());
            retryLater(pending, "describe: " + e.getMessage());
            return null;
        }
    }

    private void retryLater(Pending pending, String error) {
        int attempts = pending.attempts() + 1;
        if (attempts >= properties.maxAttempts()) {
            jdbc.sql("""
                            UPDATE dish_image SET attempts = :attempts, error = :error, next_attempt_at = NULL,
                                   status = CASE WHEN blob_sha256 IS NULL THEN 'failed' ELSE 'ready' END
                            WHERE dish_key = :key AND status = 'pending'""")
                    .param("attempts", attempts).param("error", truncate(error)).param("key", pending.key()).update();
            return;
        }
        // 1, 4, 16, 64 × retryBase
        Duration wait = properties.retryBase().multipliedBy(1L << (2 * (attempts - 1)));
        jdbc.sql("""
                        UPDATE dish_image SET attempts = :attempts, error = :error,
                               next_attempt_at = now() + make_interval(secs => :wait)
                        WHERE dish_key = :key AND status = 'pending'""")
                .param("attempts", attempts).param("error", truncate(error)).param("wait", wait.toSeconds())
                .param("key", pending.key()).update();
    }

    /** Ends a key without an image ({@code failed}); a key that still has its old image keeps it ({@code ready}). */
    private void finish(String key, String status, String error) {
        jdbc.sql("""
                        UPDATE dish_image SET status = CASE WHEN blob_sha256 IS NULL THEN :status ELSE 'ready' END,
                               error = :error, next_attempt_at = NULL
                        WHERE dish_key = :key AND status = 'pending'""")
                .param("status", status).param("error", truncate(error)).param("key", key).update();
    }

    private void recordCost(String key, String kind, String model, String status, String error, Long inputTokens,
                            Long outputTokens, BigDecimal credits, Long latencyMs) {
        BigDecimal cost = credits == null ? null
                : credits.multiply(properties.usdPerCredit()).setScale(6, RoundingMode.HALF_UP);
        recordCost(key, kind, model, status, error, inputTokens, outputTokens, credits, cost, latencyMs);
    }

    private void recordCost(String key, String kind, String model, String status, String error, Long inputTokens,
                            Long outputTokens, BigDecimal credits, BigDecimal cost, Long latencyMs) {
        jdbc.sql("""
                        INSERT INTO dish_image_cost (id, dish_key, kind, model, status, error, input_tokens, output_tokens,
                                                     credits, latency_ms, cost_usd)
                        VALUES (:id, :key, :kind, :model, :status, :error, :input, :output, :credits, :latency, :cost)""")
                .param("id", Ids.newId()).param("key", key).param("kind", kind).param("model", model)
                .param("status", status).param("error", truncate(error)).param("input", inputTokens)
                .param("output", outputTokens).param("credits", credits).param("latency", latencyMs)
                .param("cost", cost).update();
    }

    // ---------------------------------------------------------------- fuse, pause

    /** Spent today and this month (Polish calendar) on naming, descriptions and images. */
    public record Spend(BigDecimal today, BigDecimal month) {
    }

    public Spend spend() {
        return jdbc.sql("""
                        SELECT coalesce((SELECT sum(cost_usd) FROM dish_naming WHERE created_at >= %1$s), 0)
                             + coalesce((SELECT sum(cost_usd) FROM dish_image_cost WHERE created_at >= %1$s), 0) AS today,
                               coalesce((SELECT sum(cost_usd) FROM dish_naming WHERE created_at >= %2$s), 0)
                             + coalesce((SELECT sum(cost_usd) FROM dish_image_cost WHERE created_at >= %2$s), 0) AS month"""
                        .formatted(DAY_START, Limits.MONTH_START))
                .query((rs, n) -> new Spend(rs.getBigDecimal("today"), rs.getBigDecimal("month")))
                .single();
    }

    private boolean overFuse() {
        Spend spend = spend();
        return spend.today().compareTo(properties.maxUsdPerDay()) >= 0
                || spend.month().compareTo(properties.maxUsdPerMonth()) >= 0;
    }

    public boolean paused() {
        return jdbc.sql("SELECT paused_at IS NOT NULL FROM dish_image_state").query(Boolean.class).single();
    }

    private void pause(String reason) {
        int changed = jdbc.sql("""
                        UPDATE dish_image_state SET paused_at = now(), pause_reason = :reason WHERE paused_at IS NULL""")
                .param("reason", truncate(reason)).update();
        if (changed > 0) {
            log.warn("Dish image generation paused: {}", reason);
            alarms.raise(ALARM_PAUSED, null, null, "Dish image generation paused (FLUX account): " + truncate(reason)
                    + ". Fix the account, then POST /v1/admin/dish-images/resume.");
        }
    }

    // ---------------------------------------------------------------- admin

    public record State(boolean enabled, boolean active, Instant pausedAt, String pauseReason, Spend spend,
                        BigDecimal maxUsdPerDay, BigDecimal maxUsdPerMonth, Map<String, Integer> statuses) {
    }

    public record DishImageView(String dishKey, String status, String source, String description, String blobSha256,
                                int recipes, int attempts, String error, Instant createdAt, Instant readyAt,
                                BigDecimal costUsd, List<DishImageReports.OpenReport> reports) {
    }

    public State state() {
        Object[] pause = jdbc.sql("SELECT paused_at, pause_reason FROM dish_image_state")
                .query((rs, n) -> new Object[] {Jdbc.instant(rs, "paused_at"), rs.getString("pause_reason")}).single();
        Map<String, Integer> statuses = new TreeMap<>();
        jdbc.sql("SELECT status, count(*) AS n FROM dish_image GROUP BY status")
                .query((rs, n) -> statuses.put(rs.getString("status"), rs.getInt("n"))).list();
        return new State(properties.enabled(), properties.active(), (Instant) pause[0], (String) pause[1], spend(),
                properties.maxUsdPerDay(), properties.maxUsdPerMonth(), statuses);
    }

    /**
     * Images by status ({@code reported}: keys with open reports), keys with open reports first in the order of their
     * newest report, then newest images.
     */
    public List<DishImageView> list(String status, int limit, Map<String, List<DishImageReports.OpenReport>> open) {
        List<String> reported = List.copyOf(open.keySet());
        boolean onlyReported = "reported".equals(status);
        List<DishImageView> images = jdbc.sql("""
                        SELECT di.*, (SELECT count(*) FROM recipe_dish rd JOIN recipe r ON r.id = rd.recipe_id
                                      WHERE rd.dish_key = di.dish_key AND r.deleted_at IS NULL AND r.merged_into IS NULL) AS recipes,
                               (SELECT sum(c.cost_usd) FROM dish_image_cost c WHERE c.dish_key = di.dish_key) AS cost_usd
                        FROM dish_image di
                        WHERE (CAST(:status AS text) IS NULL OR di.status = :status)
                          AND (NOT :onlyReported OR di.dish_key = ANY (:reported))
                        ORDER BY array_position(:reported, di.dish_key) NULLS LAST, di.created_at DESC, di.dish_key
                        LIMIT :limit""")
                .param("status", onlyReported ? null : status).param("onlyReported", onlyReported)
                .param("reported", reported.toArray(String[]::new)).param("limit", limit)
                .query((rs, n) -> new DishImageView(rs.getString("dish_key"), rs.getString("status"),
                        rs.getString("source"), rs.getString("description"), rs.getString("blob_sha256"),
                        rs.getInt("recipes"), rs.getInt("attempts"), rs.getString("error"),
                        Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "ready_at"), rs.getBigDecimal("cost_usd"),
                        open.getOrDefault(rs.getString("dish_key"), List.of())))
                .list();
        return images;
    }

    /**
     * A new sketch for the key with another seed (and a new description when asked); the old image stays shown until
     * the new one is ready; a blocked key is unblocked this way. False for an unknown key.
     */
    public boolean regenerate(String dishKey, boolean newDescription) {
        long seed = ThreadLocalRandom.current().nextLong(1, Integer.MAX_VALUE);
        return jdbc.sql("""
                        UPDATE dish_image SET status = 'pending', seed = :seed, attempts = 0, next_attempt_at = NULL,
                               error = NULL, description = CASE WHEN :newDescription THEN NULL ELSE description END
                        WHERE dish_key = :key""")
                .param("seed", seed).param("newDescription", newDescription).param("key", dishKey).update() > 0;
    }

    /**
     * Blocks a key: its image goes away from every recipe at once and is never generated again (naming may still
     * return the key). False for an unknown key.
     */
    public boolean block(String dishKey) {
        List<String> deleted = tx.execute(status -> {
            String old = jdbc.sql("SELECT blob_sha256 FROM dish_image WHERE dish_key = :key FOR UPDATE")
                    .param("key", dishKey).query(String.class).optional().orElse(null);
            int updated = jdbc.sql("""
                            UPDATE dish_image SET status = 'blocked', blob_sha256 = NULL, media_type = NULL,
                                   next_attempt_at = NULL WHERE dish_key = :key""")
                    .param("key", dishKey).update();
            if (updated == 0) {
                return null;
            }
            recipes.refreshThumbnailsOfDish(dishKey);
            return old == null ? List.<String>of() : janitor.deleteRows(List.of(old));
        });
        if (deleted == null) {
            return false;
        }
        janitor.deleteFiles(deleted);
        return true;
    }

    /** Ends a pause after the account was fixed. */
    public void resume() {
        jdbc.sql("UPDATE dish_image_state SET paused_at = NULL, pause_reason = NULL").update();
    }

    private static String truncate(String text) {
        return text == null || text.length() <= 500 ? text : text.substring(0, 500);
    }
}
