package com.gatar.recipedealer.admin;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.feedback.FeedbackService;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

/** Feedback from the app, read as text: list, counts, status and note, deletion (also per household on request). */
@RestController
@RequestMapping("/v1/admin")
public class FeedbackAdminController {

    private static final int MAX_LIMIT = 500;

    private final FeedbackService feedback;

    public FeedbackAdminController(FeedbackService feedback) {
        this.feedback = feedback;
    }

    @GetMapping("/feedback")
    public List<FeedbackService.Item> list(@RequestParam(required = false) String status,
                                           @RequestParam(required = false) UUID householdId,
                                           @RequestParam(defaultValue = "200") int limit) {
        return feedback.list(status, householdId, Math.clamp(limit, 1, MAX_LIMIT));
    }

    @GetMapping("/feedback/counts")
    public FeedbackService.Counts counts() {
        return feedback.counts();
    }

    public record Update(String status, String adminNote) {
    }

    @PatchMapping("/feedback/{id}")
    public FeedbackService.Item update(@PathVariable UUID id, @RequestBody Update request) {
        if (!feedback.update(id, request.status(), request.adminNote())) {
            throw notFound(id);
        }
        return feedback.get(id).orElseThrow(() -> notFound(id));
    }

    public record Deleted(int deleted) {
    }

    @DeleteMapping("/feedback/{id}")
    public Deleted delete(@PathVariable UUID id) {
        if (!feedback.delete(id)) {
            throw notFound(id);
        }
        return new Deleted(1);
    }

    /** Requests for deletion: everything a household sent. */
    @DeleteMapping("/feedback")
    public Deleted deleteForHousehold(@RequestParam(required = false) UUID householdId) {
        if (householdId == null) {
            throw ApiException.badRequest("householdId is required");
        }
        return new Deleted(feedback.deleteForHousehold(householdId));
    }

    private static NotFoundException notFound(UUID id) {
        return new NotFoundException("feedback " + id + " not found");
    }
}
