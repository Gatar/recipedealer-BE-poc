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

import com.gatar.recipedealer.dishimage.DishImageService;
import com.gatar.recipedealer.web.NotFoundException;

/** Default dish images: the shared sketches, their cost, regeneration, blocking and the pause after an account error. */
@RestController
@RequestMapping("/v1/admin")
public class DishImageAdminController {

    private static final int MAX_LIMIT = 500;

    private final DishImageService service;

    public DishImageAdminController(DishImageService service) {
        this.service = service;
    }

    public record DishImages(DishImageService.State state, List<DishImageService.DishImageView> images) {
    }

    /** {@code status}: {@code pending | ready | failed | blocked}, all when omitted. */
    @GetMapping("/dish-images")
    public DishImages list(@RequestParam(required = false) String status,
                           @RequestParam(defaultValue = "200") int limit) {
        return new DishImages(service.state(), service.list(status, Math.clamp(limit, 1, MAX_LIMIT)));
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
    }

    @PostMapping("/dish-images/resume")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resume() {
        service.resume();
    }
}
