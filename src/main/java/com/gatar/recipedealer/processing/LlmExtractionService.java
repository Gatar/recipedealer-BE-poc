package com.gatar.recipedealer.processing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.capture.CaptureStatus;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.plan.AiLedger;
import com.gatar.recipedealer.plan.AiLedger.Gate;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

/**
 * Starting LLM extraction outside normal processing: a device forcing it for one capture, the admin reprocessing
 * captures, and admin model comparisons (never applied).
 */
@Service
public class LlmExtractionService {

    public static final int MAX_CAPTURES = 200;
    /** A device may try a capture again this often (admin reprocessing and automatic resumes do not count). */
    public static final int MAX_RETRIES = 2;
    /** Reasons of a failed AI reading a device may try again (the app's "Try again" button). */
    public static final java.util.Set<String> RETRYABLE = java.util.Set.of("PROCESSING_FAILED", "LLM_UNAVAILABLE",
            "LLM_REQUEST_REJECTED", "LLM_BUDGET_EXCEEDED");

    private final ExtractionCascade cascade;
    private final CaptureLoader loader;
    private final ProcessingRepository processing;
    private final JobQueue jobs;
    private final JdbcClient jdbc;
    private final AiLedger ledger;

    public LlmExtractionService(ExtractionCascade cascade, CaptureLoader loader, ProcessingRepository processing,
                                JobQueue jobs, JdbcClient jdbc, AiLedger ledger) {
        this.ledger = ledger;
        this.cascade = cascade;
        this.loader = loader;
        this.processing = processing;
        this.jobs = jobs;
        this.jdbc = jdbc;
    }

    /**
     * {@code POST /v1/captures/{captureId}/llm-extraction}: a device tries a capture again whose AI reading failed
     * ({@link #RETRYABLE}), at most {@link #MAX_RETRIES} times; the cascade starts from the first LLM step and its
     * result takes the normal path (a stored decision is applied).
     */
    @Transactional
    public void force(UUID captureId, UUID userId, UUID deviceId) {
        processing.lockState(captureId);
        requireEnabled();
        if (jobs.hasActive(captureId)) {
            throw ApiException.conflict("extraction_in_progress", "this capture is already being processed");
        }
        var state = jdbc.sql("SELECT status, reason FROM capture_state WHERE capture_id = :id").param("id", captureId)
                .query((rs, n) -> new String[] {rs.getString("status"), rs.getString("reason")}).single();
        if (!CaptureStatus.NEEDS_ATTENTION.value().equals(state[0]) || !RETRYABLE.contains(state[1])) {
            throw ApiException.conflict("not_retryable",
                    "only a capture whose automatic extraction failed can be tried again");
        }
        int retries = jdbc.sql("SELECT count(*) FROM capture_retry WHERE capture_id = :id").param("id", captureId)
                .query(Integer.class).single();
        if (retries >= MAX_RETRIES) {
            throw ApiException.conflict("retry_limit_reached",
                    "this capture was tried again " + retries + " times already, at most " + MAX_RETRIES);
        }
        Skipped problem = problem(captureId);
        if (problem != null) {
            throw ApiException.conflict(problem.error(), problem.message());
        }
        enqueueForced(captureId);
        jdbc.sql("INSERT INTO capture_retry (id, capture_id, user_id, device_id) VALUES (:id, :capture, :user, :device)")
                .param("id", Ids.newId()).param("capture", captureId).param("user", userId).param("device", deviceId)
                .update();
    }

    public record Skipped(UUID captureId, String error, String message) {
    }

    public record Reprocessing(List<UUID> queued, List<Skipped> skipped) {
    }

    /** Admin: forced cascades for the given captures, or for every capture whose state has {@code reason}. */
    @Transactional
    public Reprocessing reprocess(List<UUID> captureIds, String reason) {
        requireEnabled();
        if ((captureIds == null || captureIds.isEmpty()) == (reason == null || reason.isBlank())) {
            throw ApiException.badRequest("give either captureIds or reason");
        }
        List<UUID> ids = reason != null && !reason.isBlank()
                ? jdbc.sql("SELECT capture_id FROM capture_state WHERE reason = :reason ORDER BY updated_at")
                        .param("reason", reason).query(UUID.class).list()
                : List.copyOf(new LinkedHashSet<>(captureIds));
        if (ids.size() > MAX_CAPTURES) {
            throw ApiException.badRequest("at most " + MAX_CAPTURES + " captures at once");
        }
        List<UUID> queued = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (UUID id : ids) {
            try {
                processing.lockState(id);
            } catch (NotFoundException e) {
                skipped.add(new Skipped(id, "not_found", e.getMessage()));
                continue;
            }
            Skipped problem = problem(id);
            if (problem != null) {
                skipped.add(problem);
            } else {
                enqueueForced(id);
                queued.add(id);
            }
        }
        return new Reprocessing(queued, skipped);
    }

    public record QueuedComparison(UUID captureId, String step, UUID jobId) {
    }

    /** Admin: comparison runs of the given LLM steps; stored for the report, never applied. */
    @Transactional
    public List<QueuedComparison> compare(List<UUID> captureIds, List<String> steps) {
        requireEnabled();
        if (captureIds == null || captureIds.isEmpty() || steps == null || steps.isEmpty()) {
            throw ApiException.badRequest("captureIds and steps must not be empty");
        }
        if (captureIds.size() > MAX_CAPTURES) {
            throw ApiException.badRequest("at most " + MAX_CAPTURES + " captures at once");
        }
        List<String> known = cascade.comparisonStepNames();
        for (String step : steps) {
            if (!known.contains(step)) {
                throw ApiException.badRequest("unknown step '" + step + "'; LLM steps are " + known);
            }
        }
        List<QueuedComparison> queued = new ArrayList<>();
        for (UUID captureId : new LinkedHashSet<>(captureIds)) {
            processing.lockState(captureId);
            for (String step : new LinkedHashSet<>(steps)) {
                UUID jobId = jobs.enqueue(new ProcessingTask(captureId, step, Ids.newId(), Purpose.COMPARISON));
                queued.add(new QueuedComparison(captureId, step, jobId));
            }
        }
        return queued;
    }

    private void requireEnabled() {
        if (!cascade.llmEnabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "llm_unavailable",
                    "automatic extraction is not configured on this server");
        }
    }

    /**
     * Why a forced cascade cannot start, or null. The capture's state row must be locked. A capture over a limit of its
     * household ({@link AiLedger}) is {@code recipe_limit_reached} or {@code llm_budget_exceeded} (codes the app knows).
     */
    private Skipped problem(UUID captureId) {
        if (jobs.hasActive(captureId)) {
            return new Skipped(captureId, "extraction_in_progress", "this capture is already being processed");
        }
        Gate gate = ledger.check(captureId);
        if (gate.blocked()) {
            return new Skipped(captureId, gate == Gate.RECIPE_LIMIT ? "recipe_limit_reached" : "llm_budget_exceeded",
                    ProcessingService.message(gate));
        }
        try {
            return cascade.hasLlmInput(loader.load(captureId)) ? null
                    : new Skipped(captureId, "no_llm_input", "this capture has no attachments or text for automatic extraction");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void enqueueForced(UUID captureId) {
        jobs.enqueue(new ProcessingTask(captureId, cascade.firstLlmStep(), Ids.newId(), Purpose.FORCED));
        processing.setState(captureId, CaptureStatus.PROCESSING, null, null);
    }
}
