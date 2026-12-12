package com.gatar.recipedealer.dishimage;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The starter catalog shipped with the backend ({@code dish-catalog/catalog.json} + WebP images): sketches made with
 * the same model and prompt as the generated ones (built in the meta-repo's {@code experiments/dish-images}), and the
 * fixed keys of the sample recipes (pack → title → key), which never go through naming.
 */
@Component
public class DishCatalog {

    static final String ROOT = "dish-catalog/";

    public record Dish(String dishKey, String description, String image) {
    }

    private final String model;
    private final String promptVersion;
    private final long seed;
    private final List<Dish> dishes;
    private final Map<String, Map<String, String>> samples;

    public DishCatalog(JsonMapper json) {
        JsonNode root;
        try (InputStream in = new ClassPathResource(ROOT + "catalog.json").getInputStream()) {
            root = json.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the dish catalog", e);
        }
        model = root.path("model").asString();
        promptVersion = root.path("promptVersion").asString();
        seed = root.path("seed").asLong(42);
        dishes = root.path("dishes").valueStream()
                .map(d -> new Dish(DishPrompts.normalizeKey(d.path("dishKey").asString()),
                        DishPrompts.cleanDescription(d.path("description").asString()), d.path("image").asString()))
                .toList();
        Map<String, Map<String, String>> packs = new LinkedHashMap<>();
        root.path("samples").properties().forEach(pack -> {
            Map<String, String> titles = new LinkedHashMap<>();
            pack.getValue().properties().forEach(t -> titles.put(t.getKey(), DishPrompts.normalizeKey(t.getValue().asString())));
            packs.put(pack.getKey(), Map.copyOf(titles));
        });
        samples = Map.copyOf(packs);
    }

    public String model() {
        return model;
    }

    public String promptVersion() {
        return promptVersion;
    }

    public long seed() {
        return seed;
    }

    public List<Dish> dishes() {
        return dishes;
    }

    /** The fixed key of a sample recipe whose title is still the pack's title. */
    public Optional<String> sampleKey(String pack, String title) {
        Map<String, String> titles = samples.get(pack);
        return titles == null || title == null ? Optional.empty() : Optional.ofNullable(titles.get(title.strip()));
    }

    /** The pack → title → key map, for the SQL that assigns sample keys. */
    public Map<String, Map<String, String>> samples() {
        return samples;
    }

    public InputStream open(Dish dish) throws IOException {
        return new ClassPathResource(ROOT + dish.image()).getInputStream();
    }
}
