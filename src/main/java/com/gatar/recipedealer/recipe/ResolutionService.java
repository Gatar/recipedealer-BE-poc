package com.gatar.recipedealer.recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.capture.CaptureStatus;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.processing.ProcessingRepository;
import com.gatar.recipedealer.processing.ProcessingRepository.RunStatus;
import com.gatar.recipedealer.processing.StoredCandidate;
import com.gatar.recipedealer.recipe.RecipeRepository.Origin;
import com.gatar.recipedealer.recipe.ResolutionRepository.Action;
import com.gatar.recipedealer.recipe.ResolutionRepository.Resolution;
import com.gatar.recipedealer.tag.AutoTagRepository;
import com.gatar.recipedealer.tag.TagService;
import com.gatar.recipedealer.translation.AutoTranslationRepository;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

/**
 * The user's NEW / UPDATE decision per candidate. A decision may arrive before processing has finished; it is
 * stored and applied as soon as the candidate exists. Processing and resolutions of one capture are serialized by
 * the lock on its state row.
 */
@Service
public class ResolutionService {

    public static final int MAX_CANDIDATES = 100;
    public static final String TARGET_GONE = "TARGET_GONE";
    public static final String RECIPE_LIMIT_REACHED = "RECIPE_LIMIT_REACHED";

    private final ProcessingRepository processing;
    private final ResolutionRepository resolutions;
    private final RecipeRepository recipes;
    private final RevisionService revisions;
    private final TagService tags;
    private final AutoTagRepository autoTags;
    private final AutoTranslationRepository translations;
    private final CandidateService matches;
    private final Households households;

    public ResolutionService(ProcessingRepository processing, ResolutionRepository resolutions, RecipeRepository recipes,
                             RevisionService revisions, TagService tags, AutoTagRepository autoTags,
                             AutoTranslationRepository translations, CandidateService matches, Households households) {
        this.households = households;
        this.processing = processing;
        this.resolutions = resolutions;
        this.recipes = recipes;
        this.revisions = revisions;
        this.tags = tags;
        this.autoTags = autoTags;
        this.translations = translations;
        this.matches = matches;
    }

    /**
     * {@code PUT /v1/captures/{id}/extracted/{index}/resolution}. Idempotent. {@code tagIds} (NEW only) are assigned
     * to the new recipe.
     */
    @Transactional
    public void request(UUID captureId, int index, Action action, UUID targetRecipeId, List<String> tagIds,
                        DevicePrincipal device) {
        if (index < 0 || index >= MAX_CANDIDATES) {
            throw ApiException.badRequest("candidate index must be between 0 and " + (MAX_CANDIDATES - 1));
        }
        if (action == null) {
            throw ApiException.badRequest("action must be NEW or UPDATE");
        }
        if ((action == Action.UPDATE) != (targetRecipeId != null)) {
            throw ApiException.badRequest(action == Action.UPDATE ? "UPDATE requires recipeId" : "NEW must not have a recipeId");
        }
        if (action == Action.UPDATE && tagIds != null && !tagIds.isEmpty()) {
            throw ApiException.badRequest("tags can be chosen only with NEW");
        }
        List<String> chosen = List.copyOf(tags.requireExisting(device.householdId(), tagIds));
        processing.lockState(captureId);
        if (action == Action.UPDATE && (!households.hasRecipe(device.householdId(), targetRecipeId)
                || recipes.liveTarget(targetRecipeId).isEmpty())) {
            throw ApiException.conflict("recipe_gone", "recipe " + targetRecipeId + " does not exist or was deleted");
        }

        var existing = resolutions.find(captureId, index);
        boolean same = existing.map(r -> r.action() == action && java.util.Objects.equals(r.targetRecipeId(), targetRecipeId))
                .orElse(false);
        if (existing.isPresent() && existing.get().applied()) {
            if (same) {
                return;
            }
            throw ApiException.conflict("already_resolved", "candidate " + index + " was already resolved differently");
        }
        if (action == Action.NEW) {
            Integer full = households.fullRecipeLimit(device.householdId());
            if (full != null) {
                throw ApiException.conflict("recipe_limit_reached", limitMessage(full));
            }
        }
        if (!same || !existing.get().tags().equals(chosen)) {
            resolutions.upsertPending(captureId, index, action, targetRecipeId, chosen, device.personId(), device.deviceId());
        }

        var run = processing.latestCompletedRun(captureId);
        if (run.isPresent() && run.get().status() == RunStatus.SUCCEEDED) {
            List<StoredCandidate> candidates = processing.candidates(run.get().id());
            if (index >= candidates.size()) {
                throw new NotFoundException("capture " + captureId + " has no candidate " + index);
            }
            apply(captureId, run.get().id(), candidates, false);
        }
    }

    /**
     * Stores NEW, in the name of the capture's device, for every candidate without a decision that matches no existing
     * recipe ({@link CandidateService#hasMatch}); {@link #apply} then creates the recipes. {@code url}: the capture's
     * source URL, or null when it does not describe the candidate alone.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void decideUnmatchedAsNew(UUID captureId, List<StoredCandidate> candidates, String url, UUID userId,
                                     UUID deviceId) {
        var decided = resolutions.forCapture(captureId).stream().map(Resolution::index).collect(Collectors.toSet());
        UUID householdId = households.ofCapture(captureId);
        for (StoredCandidate candidate : candidates) {
            if (!decided.contains(candidate.index())
                    && !matches.hasMatch(householdId, RecipeContent.title(candidate.content()), url, candidate.keys())) {
                resolutions.upsertPending(captureId, candidate.index(), Action.NEW, null, List.of(), userId, deviceId);
            }
        }
    }

    /**
     * Applies stored decisions to the candidates of a finished run and updates the capture state. With
     * {@code newRun} (reprocessing), candidates already resolved earlier update their recipe automatically, which
     * never moves a head with origin {@code USER}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(UUID captureId, UUID runId, List<StoredCandidate> candidates, boolean newRun) {
        Map<Integer, Resolution> byIndex = resolutions.forCapture(captureId).stream()
                .collect(Collectors.toMap(Resolution::index, Function.identity()));
        boolean targetGone = false;
        Integer fullLimit = null;
        for (StoredCandidate candidate : candidates) {
            Resolution resolution = byIndex.get(candidate.index());
            if (resolution == null) {
                continue;
            }
            if (!resolution.applied()) {
                Applied applied = applyDecision(captureId, runId, candidate, resolution);
                targetGone |= applied == Applied.TARGET_GONE;
                if (applied == Applied.LIMIT_REACHED) {
                    fullLimit = households.fullRecipeLimit(households.ofCapture(captureId));
                }
            } else if (newRun && resolution.appliedRecipeId() != null) {
                applyAutomatic(captureId, runId, candidate, resolution.appliedRecipeId());
            }
        }
        updateState(captureId, candidates, targetGone, fullLimit);
    }

    private enum Applied { APPLIED, TARGET_GONE, LIMIT_REACHED }

    private static String limitMessage(int limit) {
        return "The household has reached its limit of " + limit + " recipes; delete a recipe and choose again.";
    }

    /** After the capture's taggings finished: the state as the capture's current result gives it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void refreshState(UUID captureId) {
        processing.lockState(captureId);
        processing.latestCompletedRun(captureId)
                .filter(run -> run.status() == RunStatus.SUCCEEDED)
                .ifPresent(run -> apply(captureId, run.id(), processing.candidates(run.id()), false));
    }

    /**
     * {@code TARGET_GONE}: the UPDATE target disappeared and the user has to decide again; {@code LIMIT_REACHED}: the
     * household has no room for the NEW recipe, the decision stays pending.
     */
    private Applied applyDecision(UUID captureId, UUID runId, StoredCandidate candidate, Resolution resolution) {
        var content = new RevisionService.Content(candidate.content(), candidate.schemaVersion(), Origin.MACHINE, runId,
                captureId, resolution.userId(), resolution.deviceId(), candidate.needsReview());
        RevisionService.Outcome outcome;
        List<String> messages = new ArrayList<>();
        UUID householdId = households.ofCapture(captureId);
        if (resolution.action() == Action.NEW) {
            if (households.fullRecipeLimit(householdId) != null) {
                return Applied.LIMIT_REACHED;
            }
            outcome = revisions.createRecipe(householdId, content);
            tags.assignToNewRecipe(householdId, outcome.recipeId(), resolution.tags());
            // a translated recipe is tagged after its translation (AutoTranslator)
            boolean translating = translations.request(outcome.recipeId(), captureId, candidate.content(),
                    resolution.tags().isEmpty());
            if (!translating && resolution.tags().isEmpty()) {
                autoTags.request(outcome.recipeId(), captureId);
            }
            messages.add("Created recipe \"" + titleOf(outcome.recipeId()) + "\".");
        } else {
            var target = recipes.liveTarget(resolution.targetRecipeId());
            if (target.isEmpty()) {
                resolutions.delete(captureId, candidate.index());
                return Applied.TARGET_GONE;
            }
            outcome = revisions.addRevision(target.get(), content, true);
            if (outcome.headMoved()) {
                translations.request(outcome.recipeId(), captureId, candidate.content(), false);
            }
            messages.add((outcome.created() ? "Updated recipe \"" : "Recipe already up to date: \"")
                    + titleOf(outcome.recipeId()) + "\".");
        }
        messages.addAll(attachKeys(captureId, candidate, outcome.recipeId()));
        resolutions.markApplied(captureId, candidate.index(), runId, outcome.recipeId(), outcome.revisionId(),
                String.join(" ", messages));
        return Applied.APPLIED;
    }

    private void applyAutomatic(UUID captureId, UUID runId, StoredCandidate candidate, UUID recipeId) {
        recipes.liveTarget(recipeId).ifPresent(target -> {
            var content = new RevisionService.Content(candidate.content(), candidate.schemaVersion(), Origin.MACHINE,
                    runId, captureId, null, null, candidate.needsReview());
            // a re-read of a capture that asked for a translation is translated again (unless in that language)
            if (revisions.addRevision(target, content, false).headMoved()) {
                translations.request(target, captureId, candidate.content(), false);
            }
            attachKeys(captureId, candidate, target);
        });
    }

    /** Adds the capture's keys to the recipe; keys owned by another recipe are reported, not moved. */
    private List<String> attachKeys(UUID captureId, StoredCandidate candidate, UUID recipeId) {
        List<String> messages = new ArrayList<>();
        UUID householdId = households.ofRecipe(recipeId);
        for (RecipeKey key : candidate.keys()) {
            UUID owner = recipes.addKey(householdId, key, recipeId, captureId);
            if (!owner.equals(recipeId)) {
                messages.add("The %s %s already belongs to recipe \"%s\" (%s)."
                        .formatted(key.kind() == RecipeKey.Kind.CANONICAL_URL ? "URL" : "JSON-LD id", key.value(),
                                titleOf(owner), owner));
            }
        }
        return messages;
    }

    /** @param fullLimit the household's recipe limit when a NEW decision could not be applied for it, else null */
    private void updateState(UUID captureId, List<StoredCandidate> candidates, boolean targetGone, Integer fullLimit) {
        Map<Integer, Resolution> byIndex = resolutions.forCapture(captureId).stream()
                .collect(Collectors.toMap(Resolution::index, Function.identity()));
        boolean allApplied = candidates.stream()
                .allMatch(c -> byIndex.containsKey(c.index()) && byIndex.get(c.index()).applied());
        if (allApplied && (translations.hasPending(captureId) || autoTags.hasPending(captureId))) {
            // done once the new recipes are translated and tagged, so the app's sync after done gets the result
            processing.setState(captureId, CaptureStatus.PROCESSING, null, null);
        } else if (allApplied) {
            String message = candidates.stream().map(c -> byIndex.get(c.index()).message())
                    .filter(java.util.Objects::nonNull).collect(Collectors.joining(" "));
            processing.setState(captureId, CaptureStatus.DONE, null, message.isEmpty() ? null : message);
        } else if (targetGone) {
            processing.setState(captureId, CaptureStatus.NEEDS_DECISION, TARGET_GONE,
                    "The recipe chosen for this capture was deleted; please choose again.");
        } else if (fullLimit != null) {
            processing.setState(captureId, CaptureStatus.NEEDS_ATTENTION, RECIPE_LIMIT_REACHED, limitMessage(fullLimit));
        } else {
            processing.setState(captureId, CaptureStatus.NEEDS_DECISION, null, null);
        }
    }

    private String titleOf(UUID recipeId) {
        return recipes.title(recipeId).orElse("");
    }
}
