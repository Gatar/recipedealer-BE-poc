package com.gatar.recipedealer.processing;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.capture.CaptureStatus;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.plan.AiLedger;
import com.gatar.recipedealer.plan.Alarms;
import com.gatar.recipedealer.processing.ProcessingRepository.RunStatus;
import com.gatar.recipedealer.recipe.ResolutionService;

/**
 * The background side of the household limits, run every few minutes ({@link LimitPoller}):
 * <ul>
 * <li>{@link #resume}: a capture that waits for a limit ({@code needs_attention} with {@code LLM_BUDGET_EXCEEDED} or
 * {@code RECIPE_LIMIT_REACHED}) starts again once there is room: after a recipe is deleted, a limit changed, a grant,
 * premium, a new month, or 24 h after the oldest miss. A NEW decision that waited for the recipe limit is applied; a
 * capture that waited for AI gets a forced cascade (which never replaces an applied result with nothing).</li>
 * <li>{@link #sweepReservations}: an AI reservation older than 30 minutes whose capture has no queued or running job
 * was left behind by an interrupted job (should not happen); it is removed, the capture needs attention like after a
 * failed call, and the admin gets an alarm with the capture id.</li>
 * </ul>
 */
@Component
public class WaitingCaptures {

    static final int BATCH = 200;

    private static final Logger log = LoggerFactory.getLogger(WaitingCaptures.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ProcessingRepository processing;
    private final JobQueue jobs;
    private final ExtractionCascade cascade;
    private final AiLedger ledger;
    private final Households households;
    private final ResolutionService resolutions;
    private final Alarms alarms;

    public WaitingCaptures(JdbcClient jdbc, TransactionTemplate tx, ProcessingRepository processing, JobQueue jobs,
                           ExtractionCascade cascade, AiLedger ledger, Households households,
                           ResolutionService resolutions, Alarms alarms) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.processing = processing;
        this.jobs = jobs;
        this.cascade = cascade;
        this.ledger = ledger;
        this.households = households;
        this.resolutions = resolutions;
        this.alarms = alarms;
    }

    /** Starts the waiting captures that fit now; returns how many. */
    public int resume() {
        List<UUID> waiting = jdbc.sql("""
                        SELECT capture_id FROM capture_state
                        WHERE status = :status AND reason IN (:reasons) ORDER BY updated_at LIMIT :max""")
                .param("status", CaptureStatus.NEEDS_ATTENTION.value())
                .param("reasons", List.of(ProcessingService.LLM_BUDGET_EXCEEDED, ResolutionService.RECIPE_LIMIT_REACHED))
                .param("max", BATCH)
                .query(UUID.class).list();
        int resumed = 0;
        for (UUID captureId : waiting) {
            Boolean started = tx.execute(status -> resume(captureId));
            if (Boolean.TRUE.equals(started)) {
                resumed++;
            }
        }
        if (resumed > 0) {
            log.info("Resumed {} capture(s) that waited for a household limit", resumed);
        }
        return resumed;
    }

    private boolean resume(UUID captureId) {
        if (processing.lockState(captureId) != CaptureStatus.NEEDS_ATTENTION || jobs.hasActive(captureId)) {
            return false;
        }
        String reason = jdbc.sql("SELECT reason FROM capture_state WHERE capture_id = :id").param("id", captureId)
                .query(String.class).optional().orElse(null);
        boolean extracted = processing.latestCompletedRun(captureId).filter(run -> run.status() == RunStatus.SUCCEEDED)
                .isPresent();
        if (ResolutionService.RECIPE_LIMIT_REACHED.equals(reason) && extracted) {
            // a NEW decision waits for room
            if (households.fullRecipeLimit(households.ofCapture(captureId)) != null) {
                return false;
            }
            resolutions.refreshState(captureId);
            return true;
        }
        if (!(ProcessingService.LLM_BUDGET_EXCEEDED.equals(reason) || ResolutionService.RECIPE_LIMIT_REACHED.equals(reason))
                || !cascade.llmEnabled() || ledger.reserve(captureId).blocked()) {
            return false;
        }
        jobs.enqueue(new ProcessingTask(captureId, cascade.firstLlmStep(), Ids.newId(), Purpose.FORCED));
        processing.setState(captureId, CaptureStatus.PROCESSING, null, null);
        return true;
    }

    private record Reservation(UUID captureId, UUID householdId) {
    }

    /** Removes AI reservations left behind by interrupted jobs; returns how many. */
    public int sweepReservations() {
        List<Reservation> hanging = jdbc.sql("""
                        SELECT l.capture_id, l.household_id FROM ai_ledger l
                        WHERE l.kind = 'usage' AND l.state = 'reserved' AND l.created_at < now() - interval '30 minutes'
                          AND NOT EXISTS (SELECT 1 FROM job j WHERE j.capture_id = l.capture_id AND j.kind = :kind
                                            AND j.status IN ('queued', 'running'))
                        ORDER BY l.created_at LIMIT :max""")
                .param("kind", JobQueue.PROCESS_CAPTURE).param("max", BATCH)
                .query((rs, n) -> new Reservation(rs.getObject("capture_id", UUID.class),
                        rs.getObject("household_id", UUID.class)))
                .list();
        int swept = 0;
        for (Reservation reservation : hanging) {
            Boolean removed = tx.execute(status -> {
                CaptureStatus state = processing.lockState(reservation.captureId());
                if (jobs.hasActive(reservation.captureId()) || !ledger.release(reservation.captureId())) {
                    return false;
                }
                if (state == CaptureStatus.PROCESSING) {
                    processing.setState(reservation.captureId(), CaptureStatus.NEEDS_ATTENTION, JobWorker.PROCESSING_FAILED,
                            "Automatic extraction was interrupted; please try again.");
                }
                alarms.raise(Alarms.HANGING_RESERVATION, reservation.householdId(), reservation.captureId(),
                        "An AI reservation of capture " + reservation.captureId()
                                + " outlived its job and was removed; this points to a bug.");
                return true;
            });
            if (Boolean.TRUE.equals(removed)) {
                log.error("Removed a hanging AI reservation of capture {}", reservation.captureId());
                swept++;
            }
        }
        return swept;
    }
}
