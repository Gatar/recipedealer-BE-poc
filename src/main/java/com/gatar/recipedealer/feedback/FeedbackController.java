package com.gatar.recipedealer.feedback;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DevicePrincipal;

/** {@code POST /v1/feedback}: feedback text from the app (any device of a household; never audio). */
@RestController
public class FeedbackController {

    private final FeedbackService feedback;

    public FeedbackController(FeedbackService feedback) {
        this.feedback = feedback;
    }

    public record Created(UUID feedbackId) {
    }

    @PostMapping("/v1/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    public Created submit(@RequestBody FeedbackService.Submission request, @AuthenticationPrincipal DevicePrincipal device) {
        return new Created(feedback.submit(request, device));
    }
}
