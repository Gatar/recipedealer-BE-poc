package com.gatar.recipedealer.admin;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.auth.DeviceTokenService.Device;
import com.gatar.recipedealer.auth.DeviceTokenService.Enrollment;
import com.gatar.recipedealer.household.Households;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Admin enrollment, devices and persons across households. */
@RestController
@RequestMapping("/v1/admin")
public class AdminController {

    private final DeviceTokenService tokens;
    private final JdbcClient jdbc;

    public AdminController(DeviceTokenService tokens, JdbcClient jdbc) {
        this.tokens = tokens;
        this.jdbc = jdbc;
    }

    /**
     * A device for an existing person ({@code personId}) or for a new person ({@code personName}) of
     * {@code householdId} (default household when missing); beyond the device limit.
     */
    public record EnrollmentRequest(UUID personId, @Size(max = 50) String personName,
                                    @NotBlank @Size(max = 100) String deviceName, UUID householdId) {
    }

    @PostMapping("/enrollments")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Enrollment enroll(@Valid @RequestBody EnrollmentRequest request) {
        if ((request.personId() == null) == (request.personName() == null || request.personName().isBlank())) {
            throw ApiException.badRequest("give either personId or personName");
        }
        if (request.personId() != null) {
            boolean live = jdbc.sql("""
                            SELECT EXISTS (SELECT 1 FROM person p JOIN household h ON h.id = p.household_id
                                           WHERE p.id = :id AND p.deleted_at IS NULL AND h.deleted_at IS NULL)""")
                    .param("id", request.personId()).query(Boolean.class).single();
            if (!live) {
                throw new NotFoundException("person " + request.personId() + " not found");
            }
            return tokens.enrollPerson(request.personId(), request.deviceName());
        }
        UUID householdId = request.householdId() == null ? Households.DEFAULT_ID : request.householdId();
        boolean live = jdbc.sql("SELECT EXISTS (SELECT 1 FROM household WHERE id = :id AND deleted_at IS NULL)")
                .param("id", householdId).query(Boolean.class).single();
        if (!live) {
            throw new NotFoundException("household " + householdId + " not found");
        }
        return tokens.enroll(householdId, request.personName(), request.deviceName());
    }

    @GetMapping("/devices")
    public List<Device> devices() {
        return tokens.devices();
    }

    public record DeviceUpdate(String deviceName) {
    }

    @PatchMapping("/devices/{deviceId}")
    public Device rename(@PathVariable UUID deviceId, @RequestBody DeviceUpdate request) {
        if (!tokens.rename(deviceId, request == null ? null : request.deviceName())) {
            throw new NotFoundException("device " + deviceId + " not found");
        }
        return tokens.devices().stream().filter(d -> d.deviceId().equals(deviceId)).findFirst()
                .orElseThrow(() -> new NotFoundException("device " + deviceId + " not found"));
    }

    @DeleteMapping("/devices/{deviceId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable UUID deviceId) {
        if (!tokens.revoke(deviceId)) {
            throw new NotFoundException("device " + deviceId + " not found");
        }
    }

    /**
     * Removes a person for good (devices revoked, name wiped; recipes stay). Not the owner of its household: 409
     * {@code owner_cannot_leave} (the admin assigns no identities, docs/accounts-simplification.md §6).
     */
    @DeleteMapping("/persons/{personId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void deletePerson(@PathVariable UUID personId) {
        boolean owner = jdbc.sql("SELECT EXISTS (SELECT 1 FROM household WHERE owner_person_id = :id)")
                .param("id", personId).query(Boolean.class).single();
        if (owner) {
            throw ApiException.conflict("owner_cannot_leave", "the owner of a household cannot be removed");
        }
        if (!tokens.deletePerson(personId)) {
            throw new NotFoundException("person " + personId + " not found");
        }
    }
}
