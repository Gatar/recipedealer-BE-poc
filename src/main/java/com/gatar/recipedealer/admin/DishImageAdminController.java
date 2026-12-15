package com.gatar.recipedealer.admin;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.dishimage.DishImageReports;
import com.gatar.recipedealer.dishimage.DishImageService;
import com.gatar.recipedealer.web.NotFoundException;

/** Default dish images: the shared sketches, their cost, regeneration, blocking and the pause after an account error. */
@RestController
@RequestMapping("/v1/admin")
public class DishImageAdminController {

    private static final int MAX_LIMIT = 500;

    private final DishImageService service;
    private final DishImageReports reports;

    public DishImageAdminController(DishImageService service, DishImageReports reports) {
        this.service = service;
        this.reports = reports;
    }

    /** {@code reportedKeys}: keys with open reports. */
    public record DishImages(DishImageService.State state, int reportedKeys, List<DishImageService.DishImageView> images) {
    }

    /**
     * {@code status}: {@code pending | ready | failed | blocked}, or {@code reported} (keys with open reports), all when
     * omitted. Keys with open reports come first (newest report first), with those reports.
     */
    @GetMapping("/dish-images")
    public DishImages list(@RequestParam(required = false) String status,
                           @RequestParam(defaultValue = "200") int limit) {
        var open = reports.open();
        return new DishImages(service.state(), open.size(),
                service.list(status, Math.clamp(limit, 1, MAX_LIMIT), open));
    }

    /** Marks the key's open reports resolved; the image stays as it is. */
    @PostMapping("/dish-images/{dishKey}/resolve-reports")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resolveReports(@PathVariable String dishKey) {
        if (reports.resolve(dishKey) == 0) {
            throw new NotFoundException("no open reports of " + dishKey);
        }
    }

    /** {@code newDescription}: also write the description again (default false). */
    public record RegenerateRequest(Boolean newDescription) {
    }

    @PostMapping("/dish-images/{dishKey}/regenerate")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void regenerate(@PathVariable String dishKey, @RequestBody(required = false) RegenerateRequest request) {
        if (!service.regenerate(dishKey, request != null && Boolean.TRUE.equals(request.newDescription()))) {
            throw new NotFoundException("dish image " + dishKey + " not found");
        }
    }

    @PostMapping("/dish-images/{dishKey}/block")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void block(@PathVariable String dishKey) {
        if (!service.block(dishKey)) {
            throw new NotFoundException("dish image " + dishKey + " not found");
        }
        reports.resolve(dishKey);
    }

    @PostMapping("/dish-images/resume")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resume() {
        service.resume();
    }
}
