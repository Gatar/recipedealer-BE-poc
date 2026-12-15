package com.gatar.recipedealer.diagnostics;

import java.io.IOException;
import java.io.InputStream;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.web.ApiException;

/**
 * {@code POST /v1/diagnostics/crash-reports}: open without a login (preview mode, crashes before a login). A valid
 * token ties the report to its device; a missing, unknown, revoked or paused token makes it anonymous, never 401
 * (the app would treat 401 as a lost login). The body is read with a bound before parsing: Spring's size limits
 * cover multipart only and Caddy lets 50 MiB through.
 */
@RestController
public class CrashReportController {

    private final CrashReportService reports;

    public CrashReportController(CrashReportService reports) {
        this.reports = reports;
    }

    @PostMapping("/v1/diagnostics/crash-reports")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void report(HttpServletRequest request, @AuthenticationPrincipal DevicePrincipal device) throws IOException {
        if (!reports.enabled()) {
            return;
        }
        if (request.getContentLengthLong() > CrashReportService.MAX_BODY_BYTES) {
            throw tooLarge();
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes(CrashReportService.MAX_BODY_BYTES + 1);
        }
        if (body.length > CrashReportService.MAX_BODY_BYTES) {
            throw tooLarge();
        }
        reports.accept(body, device);
    }

    private static ApiException tooLarge() {
        return new ApiException(HttpStatus.CONTENT_TOO_LARGE, "crash_report_too_large",
                "the crash report is larger than " + CrashReportService.MAX_BODY_BYTES + " bytes");
    }
}
