package com.gatar.recipedealer.admin;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.diagnostics.CrashReportService;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

/** Crash reports of the app: groups, lists (also per household / device for access requests), details, deletion. */
@RestController
@RequestMapping("/v1/admin")
public class CrashReportAdminController {

    private static final int MAX_LIMIT = 500;

    private final CrashReportService reports;

    public CrashReportAdminController(CrashReportService reports) {
        this.reports = reports;
    }

    /** {@code since}: ISO instant, default 30 days ago; {@code buildType}: default {@code release}, {@code all}. */
    @GetMapping("/crash-reports/groups")
    public List<CrashReportService.Group> groups(@RequestParam(required = false) Instant since,
                                                 @RequestParam(defaultValue = "release") String buildType,
                                                 @RequestParam(defaultValue = "200") int limit) {
        return reports.groups(since != null ? since : Instant.now().minus(30, ChronoUnit.DAYS),
                "all".equals(buildType) ? null : buildType, Math.clamp(limit, 1, MAX_LIMIT));
    }

    @GetMapping("/crash-reports")
    public List<CrashReportService.Summary> list(@RequestParam(required = false) String fingerprint,
                                                 @RequestParam(required = false) Integer versionCode,
                                                 @RequestParam(required = false) UUID householdId,
                                                 @RequestParam(required = false) UUID deviceId,
                                                 @RequestParam(defaultValue = "100") int limit) {
        return reports.list(new CrashReportService.Filter(fingerprint, versionCode, householdId, deviceId),
                Math.clamp(limit, 1, MAX_LIMIT));
    }

    @GetMapping("/crash-reports/{id}")
    public CrashReportService.Detail detail(@PathVariable UUID id) {
        return reports.detail(id).orElseThrow(() -> new NotFoundException("crash report " + id + " not found"));
    }

    public record Deleted(int deleted) {
    }

    /** Exactly one of {@code householdId} / {@code deviceId}. */
    @DeleteMapping("/crash-reports")
    public Deleted delete(@RequestParam(required = false) UUID householdId,
                          @RequestParam(required = false) UUID deviceId) {
        if ((householdId == null) == (deviceId == null)) {
            throw ApiException.badRequest("exactly one of householdId or deviceId is required");
        }
        return new Deleted(reports.delete(householdId, deviceId));
    }
}
