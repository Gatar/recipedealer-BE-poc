package com.gatar.recipedealer.capture;

import java.io.IOException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.processing.LlmExtractionService;
import com.gatar.recipedealer.recipe.ResolutionRepository.Action;
import com.gatar.recipedealer.recipe.ResolutionService;
import com.gatar.recipedealer.web.ApiException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/v1/captures")
public class CaptureController {

    private final CaptureIngestService ingest;
    private final CaptureQueryService queries;
    private final ResolutionService resolutions;
    private final LlmExtractionService llm;
    private final CaptureDeletionService deletions;
    private final Households households;

    public CaptureController(CaptureIngestService ingest, CaptureQueryService queries, ResolutionService resolutions,
                             LlmExtractionService llm, CaptureDeletionService deletions, Households households) {
        this.households = households;
        this.ingest = ingest;
        this.queries = queries;
        this.resolutions = resolutions;
        this.llm = llm;
        this.deletions = deletions;
    }

    /** Multipart: part {@code capture} (JSON) plus one part per attachment, named like {@code attachments[].name}. */
    /** Header {@value}: translate a new recipe from this capture into that language (ISO 639 code, e.g. {@code pl}). */
    public static final String TRANSLATE_TO = "Translate-To";

    @PutMapping(path = "/{captureId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CaptureView> put(@PathVariable UUID captureId, HttpServletRequest request,
                                           @RequestHeader(name = TRANSLATE_TO, required = false) String translateTo,
                                           @AuthenticationPrincipal DevicePrincipal device)
            throws IOException, ServletException {
        boolean created = ingest.ingest(captureId, request.getParts(), device, language(translateTo));
        return ResponseEntity.status(created ? HttpStatus.CREATED : HttpStatus.OK).body(queries.view(captureId));
    }

    /** {@code pl}, {@code PL} and {@code pl-PL} mean {@code pl}; blank means none. */
    private static String language(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String language = header.strip().split("[-_]", 2)[0].toLowerCase(Locale.ROOT);
        if (!language.matches("[a-z]{2,3}")) {
            throw ApiException.badRequest(TRANSLATE_TO + " must be an ISO 639 language code: " + header);
        }
        return language;
    }

    @GetMapping("/{captureId}")
    public CaptureView get(@PathVariable UUID captureId, @AuthenticationPrincipal DevicePrincipal device) {
        households.requireCapture(device.householdId(), captureId);
        return queries.view(captureId);
    }

    /** The household's inbox; by default captures waiting for a decision or for attention. */
    @GetMapping
    public List<CaptureView> list(@RequestParam(defaultValue = "needs_decision,needs_attention") String status,
                                  @AuthenticationPrincipal DevicePrincipal device) {
        return queries.inbox(device.householdId(), parseStatuses(status));
    }

    /** One extracted recipe in full, to compare it with the recipe an UPDATE would change. */
    @GetMapping("/{captureId}/extracted/{index}")
    public ExtractedRecipeView extracted(@PathVariable UUID captureId, @PathVariable int index,
                                         @AuthenticationPrincipal DevicePrincipal device) {
        households.requireCapture(device.householdId(), captureId);
        return queries.extracted(captureId, index);
    }

    /** {@code tags}: tag ids for the new recipe (NEW only). */
    public record ResolutionRequest(Action action, UUID recipeId, List<String> tags) {
    }

    @PutMapping("/{captureId}/extracted/{index}/resolution")
    public CaptureView resolve(@PathVariable UUID captureId, @PathVariable int index,
                               @RequestBody ResolutionRequest request, @AuthenticationPrincipal DevicePrincipal device) {
        households.requireCapture(device.householdId(), captureId);
        resolutions.request(captureId, index, request.action(), request.recipeId(), request.tags(), device);
        return queries.view(captureId);
    }

    /** Runs the extraction cascade again from the first LLM step; 202 with the capture (now {@code processing}). */
    @PostMapping("/{captureId}/llm-extraction")
    public ResponseEntity<CaptureView> forceLlmExtraction(@PathVariable UUID captureId,
                                                          @AuthenticationPrincipal DevicePrincipal device) {
        households.requireCapture(device.householdId(), captureId);
        llm.force(captureId, device.personId(), device.deviceId());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(queries.view(captureId));
    }

    /** Deletes a capture that never became a recipe, with its attachments; 409 once it did or while it is processed. */
    @DeleteMapping("/{captureId}")
    public ResponseEntity<Void> delete(@PathVariable UUID captureId, @AuthenticationPrincipal DevicePrincipal device) {
        households.requireCapture(device.householdId(), captureId);
        deletions.delete(captureId);
        return ResponseEntity.noContent().build();
    }

    private static Set<CaptureStatus> parseStatuses(String value) {
        try {
            return Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                    .map(CaptureStatus::of)
                    .collect(Collectors.toCollection(() -> EnumSet.noneOf(CaptureStatus.class)));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("unknown status in '" + value + "'");
        }
    }
}
