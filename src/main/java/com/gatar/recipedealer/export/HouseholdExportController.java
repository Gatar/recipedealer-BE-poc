package com.gatar.recipedealer.export;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DevicePrincipal;

import jakarta.servlet.http.HttpServletResponse;

/**
 * The household data export as a ZIP ({@link HouseholdExportService}): any device of the household (once per 30 days
 * per household), and the admin for requests by e-mail (no limit; admin chain by path, see {@code SecurityConfig}).
 */
@RestController
public class HouseholdExportController {

    private static final ZoneId POLAND = ZoneId.of("Europe/Warsaw");

    private final HouseholdExportService exports;

    public HouseholdExportController(HouseholdExportService exports) {
        this.exports = exports;
    }

    @PostMapping("/v1/household/export")
    public void export(@AuthenticationPrincipal DevicePrincipal caller, HttpServletResponse response) throws IOException {
        UUID exportId = exports.startApp(caller.householdId(), caller.deviceId());
        send(exportId, caller.householdId(), "recipedealer-export-", response);
    }

    @GetMapping("/v1/admin/households/{householdId}/export")
    public void adminExport(@PathVariable UUID householdId, HttpServletResponse response) throws IOException {
        UUID exportId = exports.startAdmin(householdId);
        send(exportId, householdId, "recipedealer-export-" + householdId + "-", response);
    }

    private void send(UUID exportId, UUID householdId, String prefix, HttpServletResponse response) throws IOException {
        String name = prefix + LocalDate.now(POLAND).format(DateTimeFormatter.BASIC_ISO_DATE) + ".zip";
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        exports.write(exportId, householdId, response.getOutputStream());
    }
}
