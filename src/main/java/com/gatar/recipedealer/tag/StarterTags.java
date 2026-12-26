package com.gatar.recipedealer.tag;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tag catalog copied into every household founded by a login: without tags automatic tagging has nothing to choose
 * from. Names (ids) are English in every language, titles come in Polish and English. They are ordinary tags
 * afterwards, the household changes them as it likes.
 */
@Component
public class StarterTags {

    public static final String RESOURCE = "/tags/starter.json";

    private static final String POLISH = "pl";
    private static final String ENGLISH = "en";

    record Item(String name, String polish, String english) {

        String title(String language) {
            return POLISH.equals(language) ? polish : english;
        }
    }

    record Category(Item item, List<Item> tags) {
    }

    private final JdbcClient jdbc;
    private final List<Category> categories;

    public StarterTags(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        try (InputStream in = StarterTags.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is missing");
            }
            List<Category> list = new ArrayList<>();
            for (JsonNode category : json.readTree(in).path("categories")) {
                List<Item> tags = new ArrayList<>();
                category.path("tags").forEach(tag -> tags.add(item(tag)));
                list.add(new Category(item(category), List.copyOf(tags)));
            }
            this.categories = List.copyOf(list);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (categories.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no categories");
        }
    }

    private static Item item(JsonNode node) {
        JsonNode titles = node.path("titles");
        return new Item(TagService.name(node.path("name").asString()), TagService.title(titles.path(POLISH).asString("")),
                TagService.title(titles.path(ENGLISH).asString("")));
    }

    List<Category> categories() {
        return categories;
    }

    /**
     * Copies the catalog into a new household without tags. {@code language}: a language tag such as {@code pl} or
     * {@code en-GB}; none means Polish (apps from before the field), one without titles means English.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void copyInto(UUID householdId, String language) {
        String titles = language(language);
        for (int c = 0; c < categories.size(); c++) {
            Category category = categories.get(c);
            jdbc.sql("INSERT INTO tag_category (household_id, name, title, position) VALUES (:household, :name, :title, :position)")
                    .param("household", householdId).param("name", category.item().name())
                    .param("title", category.item().title(titles)).param("position", c).update();
            for (int t = 0; t < category.tags().size(); t++) {
                Item tag = category.tags().get(t);
                jdbc.sql("""
                                INSERT INTO tag (household_id, category, name, title, position)
                                VALUES (:household, :category, :name, :title, :position)""")
                        .param("household", householdId).param("category", category.item().name())
                        .param("name", tag.name()).param("title", tag.title(titles)).param("position", t).update();
            }
        }
    }

    private static String language(String tag) {
        if (tag == null || tag.isBlank()) {
            return POLISH;
        }
        return POLISH.equals(tag.strip().split("[-_]", 2)[0].toLowerCase(Locale.ROOT)) ? POLISH : ENGLISH;
    }
}
