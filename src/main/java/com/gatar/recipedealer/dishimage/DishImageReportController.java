package com.gatar.recipedealer.dishimage;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DevicePrincipal;

/** {@code POST /v1/recipes/{recipeId}/dish-image/report}: the app's "Report illustration" on an AI sketch. */
@RestController
public class DishImageReportController {

    private final DishImageReports reports;

    public DishImageReportController(DishImageReports reports) {
        this.reports = reports;
    }

    /** {@code comment}: optional, at most {@value DishImageReports#MAX_COMMENT} characters. */
    public record ReportRequest(String comment) {
    }

    @PostMapping("/v1/recipes/{recipeId}/dish-image/report")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void report(@PathVariable UUID recipeId, @RequestBody(required = false) ReportRequest request,
                       @AuthenticationPrincipal DevicePrincipal device) {
        reports.report(device, recipeId, request == null ? null : request.comment());
    }
}
