package com.gatar.recipedealer.capture;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.capture.CaptureView.CandidateSummary;
import com.gatar.recipedealer.capture.CaptureView.RecipeRef;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.processing.ProcessingRepository;
import com.gatar.recipedealer.recipe.RecipeContent;
import com.gatar.recipedealer.recipe.RecipeKey;
import com.gatar.recipedealer.recipe.ResolutionRepository;
import com.gatar.recipedealer.recipe.ResolutionRepository.Resolution;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

@Service
@Transactional(readOnly = true)
public class CaptureQueryService {

    public static final int INBOX_LIMIT = 200;

    private final JdbcClient jdbc;
    private final ProcessingRepository processing;
    private final ResolutionRepository resolutions;

    public CaptureQueryService(JdbcClient jdbc, ProcessingRepository processing, ResolutionRepository resolutions) {
        this.jdbc = jdbc;
        this.processing = processing;
        this.resolutions = resolutions;
    }

    private record Row(UUID captureId, CaptureStatus status, String reason, String message, java.time.Instant receivedAt,
                       java.time.Instant capturedAt, String sourceType, String sourceUrl, String title,
                       String noRecipeReason, String noRecipeLink) {
    }

    public CaptureView view(UUID captureId) {
        return rows("c.id = :id", Map.of("id", captureId)).stream().findFirst()
                .map(this::toView)
                .orElseThrow(() -> new NotFoundException("capture " + captureId + " not found"));
    }

    /** The household's captures in the given states, newest first. */
    public List<CaptureView> inbox(UUID householdId, Set<CaptureStatus> statuses) {
        if (statuses.isEmpty()) {
            throw ApiException.badRequest("status must not be empty");
        }
        var values = statuses.stream().map(CaptureStatus::value).toList();
        return rows("c.household_id = :household AND s.status IN (:statuses)",
                Map.of("household", householdId, "statuses", values)).stream().map(this::toView).toList();
    }

    private List<Row> rows(String condition, Map<String, ?> params) {
        return jdbc.sql("""
                        SELECT c.id, s.status, s.reason, s.message, c.received_at, c.captured_at, c.source_type, c.source_url,
                               nullif(btrim(c.body->'recipe'->>'title'), '') AS title,
                               nr.no_recipe_reason, nr.no_recipe_link
                        FROM capture c JOIN capture_state s ON s.capture_id = c.id
                        -- why the LLM found no recipe: the newest non-comparison run that says so (ClaudeExtractor
                        -- records it in validation_errors as no_recipe:<reason> and no_recipe_link:<url>)
                        LEFT JOIN LATERAL (
                            SELECT (SELECT substr(e, 11) FROM unnest(r.validation_errors) e
                                    WHERE starts_with(e, 'no_recipe:') LIMIT 1) AS no_recipe_reason,
                                   (SELECT substr(e, 16) FROM unnest(r.validation_errors) e
                                    WHERE starts_with(e, 'no_recipe_link:') LIMIT 1) AS no_recipe_link
                            FROM processing_run r
                            WHERE r.capture_id = c.id AND r.purpose <> 'comparison'
                              AND EXISTS (SELECT 1 FROM unnest(r.validation_errors) e WHERE starts_with(e, 'no_recipe:'))
                            ORDER BY r.started_at DESC LIMIT 1
                        ) nr ON s.reason = 'AWAITING_EXTRACTION'
                        WHERE %s
                        ORDER BY c.received_at DESC
                        LIMIT %d""".formatted(condition, INBOX_LIMIT))
                .params(params)
                .query((rs, n) -> new Row(Jdbc.uuid(rs, "id"), CaptureStatus.of(rs.getString("status")),
                        rs.getString("reason"), rs.getString("message"), Jdbc.instant(rs, "received_at"),
                        Jdbc.instant(rs, "captured_at"), rs.getString("source_type"), rs.getString("source_url"),
                        rs.getString("title"), rs.getString("no_recipe_reason"), rs.getString("no_recipe_link")))
                .list();
    }

    private CaptureView toView(Row row) {
        List<Resolution> decisions = resolutions.forCapture(row.captureId());
        List<RecipeRef> recipes = jdbc.sql("""
                        SELECT r.id, coalesce(r.title, '') AS title
                        FROM capture_resolution cr JOIN recipe r ON r.id = cr.applied_recipe_id
                        WHERE cr.capture_id = :id ORDER BY cr.idx""")
                .param("id", row.captureId())
                .query((rs, n) -> new RecipeRef(Jdbc.uuid(rs, "id"), rs.getString("title")))
                .list();
        List<CandidateSummary> candidates = row.status() == CaptureStatus.NEEDS_DECISION
                ? candidates(row.captureId(), decisions) : null;
        return new CaptureView(row.captureId(), row.status().value(), row.reason(), row.message(), recipes, candidates,
                row.receivedAt(), row.capturedAt(), row.sourceType(), row.sourceUrl(), row.title(), row.noRecipeReason(),
                row.noRecipeLink());
    }

    /** One recipe of the capture's latest completed run (the run its candidates come from), in full. */
    public ExtractedRecipeView extracted(UUID captureId, int index) {
        return processing.latestCompletedRun(captureId)
                .flatMap(run -> processing.candidates(run.id()).stream().filter(c -> c.index() == index).findFirst())
                .map(c -> new ExtractedRecipeView(c.index(), c.schemaVersion(), c.needsReview(), c.content(),
                        c.provenance()))
                .orElseThrow(() -> new NotFoundException("extracted recipe " + index + " of capture " + captureId
                        + " not found"));
    }

    private List<CandidateSummary> candidates(UUID captureId, List<Resolution> decisions) {
        Map<Integer, Resolution> byIndex = decisions.stream().collect(Collectors.toMap(Resolution::index, Function.identity()));
        return processing.latestCompletedRun(captureId)
                .map(run -> processing.candidates(run.id()).stream().map(c -> {
                    Resolution decision = byIndex.get(c.index());
                    List<String> urls = c.keys().stream().filter(k -> k.kind() == RecipeKey.Kind.CANONICAL_URL)
                            .map(RecipeKey::value).toList();
                    return new CandidateSummary(c.index(), RecipeContent.title(c.content()),
                            RecipeContent.ingredientLines(c.content()).size(), RecipeContent.stepLines(c.content()).size(),
                            c.needsReview(), urls, decision == null ? null : decision.action().name(),
                            decision == null ? null : decision.targetRecipeId());
                }).toList())
                .orElse(List.of());
    }
}
