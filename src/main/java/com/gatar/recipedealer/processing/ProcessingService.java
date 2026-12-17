package com.gatar.recipedealer.processing;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.capture.CaptureStatus;
import com.gatar.recipedealer.household.LlmBudget;
import com.gatar.recipedealer.llm.LlmException;
import com.gatar.recipedealer.llm.LlmInputBuilder;
import com.gatar.recipedealer.llm.LlmPricing;
import com.gatar.recipedealer.llm.LlmUsage;
import com.gatar.recipedealer.plan.AiLedger;
import com.gatar.recipedealer.plan.AiLedger.Gate;
import com.gatar.recipedealer.processing.ProcessingRepository.RunStatus;
import com.gatar.recipedealer.recipe.RecipeContent;
import com.gatar.recipedealer.recipe.RecipeKey;
import com.gatar.recipedealer.recipe.RecipeRepository;
import com.gatar.recipedealer.recipe.ResolutionRepository;
import com.gatar.recipedealer.recipe.ResolutionService;

import tools.jackson.databind.node.ObjectNode;

/**
 * One cascade step of one capture: extract (outside any transaction), validate, then store the run and either apply
 * it (valid), enqueue the next step (invalid, a next step exists) or end the cascade with its best non-empty result
 * (with {@code needsReview}). Comparison runs are stored only: never applied, never a state change.
 * <p>
 * AI steps go through the household's limits ({@link AiLedger}): the first one reserves an AI recipe (or the capture
 * waits with {@code needs_attention} and a limit reason until {@link WaitingCaptures} starts it again); an applied AI
 * result makes it used, an error or "no recipe" gives it back.
 */
@Service
public class ProcessingService {

    public static final String AWAITING_EXTRACTION = "AWAITING_EXTRACTION";
    /** The API key is missing, invalid, or the account cannot serve requests (e.g. no credit). */
    public static final String LLM_UNAVAILABLE = "LLM_UNAVAILABLE";
    /** The API refused this capture's request (a 4xx other than auth / credit). */
    public static final String LLM_REQUEST_REJECTED = "LLM_REQUEST_REJECTED";
    /**
     * The capture waits for AI: the household used its AI recipes, its daily AI readings without a recipe or its monthly
     * cost fuse ({@link LlmBudget}). The app (1.x) knows this reason; the message tells which limit.
     */
    public static final String LLM_BUDGET_EXCEEDED = "LLM_BUDGET_EXCEEDED";
    static final String BUDGET_MESSAGE =
            "The household used its monthly budget for automatic extraction; it is available again next month.";
    static final String AI_LIMIT_MESSAGE = "The household used the AI recipes of its plan; the capture is read "
            + "automatically once there is room again.";
    static final String MISS_LIMIT_MESSAGE = "Too many AI readings found no recipe in the last 24 hours; the capture "
            + "is read automatically later.";
    static final String RECIPE_LIMIT_MESSAGE = "The household has reached its recipe limit; the capture is read "
            + "automatically once a recipe is deleted.";

    private static final Logger log = LoggerFactory.getLogger(ProcessingService.class);

    private final CaptureLoader loader;
    private final ExtractionCascade cascade;
    private final ProcessingRepository processing;
    private final ResolutionRepository resolutionRepository;
    private final ResolutionService resolutions;
    private final JobQueue jobs;
    private final LlmPricing pricing;
    private final RecipeRepository recipes;
    private final TransactionTemplate tx;
    private final ProcessingProperties properties;
    private final AiLedger ledger;

    public ProcessingService(CaptureLoader loader, ExtractionCascade cascade, ProcessingRepository processing,
                             ResolutionRepository resolutionRepository, ResolutionService resolutions, JobQueue jobs,
                             LlmPricing pricing, RecipeRepository recipes, TransactionTemplate tx,
                             ProcessingProperties properties, AiLedger ledger) {
        this.ledger = ledger;
        this.loader = loader;
        this.cascade = cascade;
        this.processing = processing;
        this.resolutionRepository = resolutionRepository;
        this.resolutions = resolutions;
        this.jobs = jobs;
        this.pricing = pricing;
        this.recipes = recipes;
        this.tx = tx;
        this.properties = properties;
    }

    /** Normal processing from the first step (the next steps are enqueued as jobs). */
    public void process(UUID captureId) throws Exception {
        process(ProcessingTask.pipeline(captureId));
    }

    public void process(ProcessingTask task) throws Exception {
        UUID captureId = task.captureId();
        boolean comparison = task.purpose() == Purpose.COMPARISON;
        RecipeExtractor extractor;
        try {
            extractor = cascade.extractor(task.step());
        } catch (IllegalArgumentException e) {
            throw new NonRetryableProcessingException(LLM_UNAVAILABLE, e.getMessage(), e);
        }
        boolean aiStep = !ExtractionCascade.HEURISTIC.equals(task.step());
        if (aiStep && !comparison) {
            Gate gate = tx.execute(status -> {
                processing.lockState(captureId);
                return ledger.reserve(captureId);
            });
            if (gate.blocked()) {
                throw new NonRetryableProcessingException(reason(gate), message(gate), null);
            }
        }
        UUID runId = tx.execute(status -> {
            processing.lockState(captureId);
            if (!comparison) {
                processing.setState(captureId, CaptureStatus.PROCESSING, null, null);
            }
            return processing.startRun(task, extractor);
        });

        Capture capture;
        ExtractionResult result;
        List<StoredCandidate> candidates;
        try {
            capture = loader.load(captureId);
            result = extractor.extract(capture);
            candidates = candidates(capture, result);
        } catch (LlmException e) {
            tx.executeWithoutResult(status -> processing.failRun(runId, e.getMessage(), e.errorType()));
            if (e.kind() == LlmException.Kind.TRANSIENT) {
                throw e;
            }
            boolean unavailable = e.kind() == LlmException.Kind.UNAVAILABLE;
            throw new NonRetryableProcessingException(unavailable ? LLM_UNAVAILABLE : LLM_REQUEST_REJECTED,
                    (unavailable ? "Automatic extraction is unavailable: " : "Automatic extraction was refused: ")
                            + e.getMessage(), e);
        } catch (Exception e) {
            tx.executeWithoutResult(status -> processing.failRun(runId, String.valueOf(e), null));
            throw e;
        }

        List<String> errors = ExtractionValidator.validate(result, candidates,
                ExtractionCascade.HEURISTIC.equals(task.step()) && !capture.manual() ? ExtractionValidator.HEURISTIC_MIN_ITEMS : 1);
        boolean valid = errors.isEmpty();
        List<StoredCandidate> stored = valid ? candidates : candidates.stream().map(StoredCandidate::needingReview).toList();
        var finished = new FinishedRun(runId, captureId, stored, errors, result.usage(), pricing.cost(result.usage()),
                result.dishPhoto());

        tx.executeWithoutResult(status -> {
            processing.lockState(captureId);
            if (comparison) {
                finished.store(processing, valid ? RunStatus.SUCCEEDED : RunStatus.REJECTED);
            } else if (valid) {
                finished.store(processing, RunStatus.SUCCEEDED);
                apply(capture, runId, stored);
                if (aiStep) {
                    ledger.markUsed(captureId);
                }
            } else {
                // over a limit the cascade ends here: the heuristic's partial result still counts
                Optional<String> next = cascade.next(task.step(), capture);
                Gate gate = next.isPresent() ? ledger.reserve(captureId) : Gate.OK;
                if (next.isPresent() && !gate.blocked()) {
                    finished.store(processing, RunStatus.REJECTED);
                    jobs.enqueue(task.next(next.get()));
                } else {
                    endCascade(task, capture, finished, gate);
                }
            }
            if (!comparison && result.dishPhoto() != null) {
                // A new look at the photos changes the thumbnail also when the recipe content stays the same.
                recipes.refreshThumbnails(captureId);
            }
        });
        log.info("Processed capture {} ({} step {}) with {} {}: {} candidate(s){}", captureId, task.purpose().value(),
                task.step(), extractor.name(), extractor.version(), candidates.size(),
                valid ? "" : ", validation failed: " + String.join(", ", errors));
    }

    private record FinishedRun(UUID id, UUID captureId, List<StoredCandidate> candidates, List<String> errors,
                               LlmUsage usage, BigDecimal cost, DishPhotoFinding dishPhoto) {

        void store(ProcessingRepository processing, RunStatus status) {
            processing.finishRun(id, status, errors, usage, cost);
            candidates.forEach(candidate -> processing.insertCandidate(id, candidate));
            if (dishPhoto != null) {
                processing.insertDishPhoto(id, captureId, dishPhoto);
            }
        }
    }

    /** {@code needs_attention} reason of a capture that waits for a limit. */
    static String reason(Gate gate) {
        return gate == Gate.RECIPE_LIMIT ? ResolutionService.RECIPE_LIMIT_REACHED : LLM_BUDGET_EXCEEDED;
    }

    static String message(Gate gate) {
        return switch (gate) {
            case RECIPE_LIMIT -> RECIPE_LIMIT_MESSAGE;
            case AI_LIMIT -> AI_LIMIT_MESSAGE;
            case MISS_LIMIT -> MISS_LIMIT_MESSAGE;
            case BUDGET -> BUDGET_MESSAGE;
            case OK -> throw new IllegalArgumentException("not blocked");
        };
    }

    /**
     * No step passed validation: the best non-empty result of the cascade goes on (later steps win ties); if every
     * result is empty the capture waits for extraction. A forced cascade never replaces what a capture already applied.
     * {@code gate}: why no next step runs, when a limit stopped the cascade. The AI recipe counts when an AI step's
     * result is applied; when AI answered but its result is not used, that is a miss.
     */
    private void endCascade(ProcessingTask task, Capture capture, FinishedRun current, Gate gate) {
        UUID captureId = task.captureId();
        boolean aiAnswered = !ExtractionCascade.HEURISTIC.equals(task.step());
        boolean alreadyApplied = task.purpose() == Purpose.FORCED
                && resolutionRepository.forCapture(captureId).stream().anyMatch(ResolutionRepository.Resolution::applied);
        if (alreadyApplied) {
            current.store(processing, RunStatus.REJECTED);
            giveBack(captureId, aiAnswered);
            restoreState(captureId, "Automatic extraction found no complete recipe; the recipe was not changed.");
            return;
        }

        UUID bestRun = null;
        List<StoredCandidate> bestCandidates = null;
        int bestScore = 0;
        for (UUID earlier : processing.rejectedRuns(task.cascadeId())) {
            List<StoredCandidate> earlierCandidates = processing.candidates(earlier);
            int score = score(earlierCandidates);
            if (score > 0 && score >= bestScore) {
                bestRun = earlier;
                bestCandidates = earlierCandidates;
                bestScore = score;
            }
        }
        int ownScore = score(current.candidates());
        if (ownScore > 0 && ownScore >= bestScore) {
            current.store(processing, RunStatus.SUCCEEDED);
            apply(capture, current.id(), current.candidates());
            settle(captureId, aiAnswered, aiAnswered);
        } else if (bestRun != null) {
            current.store(processing, RunStatus.REJECTED);
            processing.promote(bestRun);
            apply(capture, bestRun, bestCandidates);
            settle(captureId, !ExtractionCascade.HEURISTIC.equals(processing.step(bestRun)), aiAnswered);
        } else {
            current.store(processing, RunStatus.AWAITING_EXTRACTION);
            giveBack(captureId, aiAnswered);
            boolean decided = !resolutionRepository.forCapture(captureId).isEmpty();
            processing.setState(captureId, CaptureStatus.NEEDS_ATTENTION,
                    gate.blocked() ? reason(gate) : AWAITING_EXTRACTION,
                    (gate.blocked() ? message(gate) : "No recipe could be read from this capture.")
                            + (decided ? " Your decision is saved." : ""));
        }
    }

    /** After an applied result: AI's result counts as an AI recipe; otherwise the reservation goes back. */
    private void settle(UUID captureId, boolean appliedFromAi, boolean aiAnswered) {
        if (appliedFromAi) {
            ledger.markUsed(captureId);
        } else {
            giveBack(captureId, aiAnswered);
        }
    }

    private void giveBack(UUID captureId, boolean aiAnswered) {
        if (aiAnswered) {
            ledger.recordMiss(captureId);
        } else {
            ledger.release(captureId);
        }
    }

    /** Non-empty (ingredients or steps) results only; see {@link ExtractionValidator#score}. */
    private static int score(List<StoredCandidate> candidates) {
        return candidates.stream().allMatch(c -> ReviewPolicy.isEmpty(c.content())) ? 0 : ExtractionValidator.score(candidates);
    }

    /** The state as the capture's current result gives it, after a forced cascade that changed nothing. */
    private void restoreState(UUID captureId, String message) {
        processing.latestCompletedRun(captureId)
                .filter(run -> run.status() == RunStatus.SUCCEEDED)
                .ifPresentOrElse(
                        run -> resolutions.apply(captureId, run.id(), processing.candidates(run.id()), false),
                        () -> processing.setState(captureId, CaptureStatus.DONE, null, null));
        if (processing.lockState(captureId) == CaptureStatus.DONE) {
            processing.setState(captureId, CaptureStatus.DONE, null, message);
        }
    }

    private void apply(Capture capture, UUID runId, List<StoredCandidate> candidates) {
        if (properties.autoNew()) {
            // Identity keys and the source URL describe the whole capture: only for a single candidate.
            var sourceUrl = capture.body().path("source").path("url");
            String url = candidates.size() == 1 && sourceUrl.isString() ? sourceUrl.asString() : null;
            resolutions.decideUnmatchedAsNew(capture.id(), candidates, url, capture.userId(), capture.deviceId());
        }
        resolutions.apply(capture.id(), runId, candidates, true);
    }

    private static List<StoredCandidate> candidates(Capture capture, ExtractionResult result) {
        List<RecipeCandidate> extracted = result.candidates();
        // Identity keys describe the whole capture, so they only identify a recipe if there is exactly one.
        List<RecipeKey> keys = extracted.size() == 1 ? RecipeKey.fromCapture(capture.body()) : List.of();
        List<StoredCandidate> candidates = new ArrayList<>();
        boolean chat = LlmInputBuilder.aiChat(capture);
        for (int i = 0; i < extracted.size(); i++) {
            RecipeCandidate guarded = ProvenanceGuard.apply(capture, extracted.get(i));
            // LLM answers have no photos: the page photo the phone found stays (a single recipe only)
            ObjectNode recipe = extracted.size() == 1
                    ? (ObjectNode) RecipeContent.keepingImagesOf(guarded.recipe(), capture.recipe()) : guarded.recipe();
            if (chat) {
                // a chat page's og:image is the site's logo or a preview card, never the dish: the recipe gets the
                // default dish sketch instead (photos the user added, blob: refs, stay)
                recipe = RecipeContent.withoutWebImages(recipe);
            }
            candidates.add(new StoredCandidate(i, capture.schemaVersion(), recipe,
                    RecipeContent.contentHash(recipe), guarded.provenance(),
                    ReviewPolicy.needsReview(recipe, guarded.provenance()), keys));
        }
        return candidates;
    }
}
