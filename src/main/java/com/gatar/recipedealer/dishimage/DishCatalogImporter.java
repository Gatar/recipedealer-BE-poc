package com.gatar.recipedealer.dishimage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.blob.BlobRef;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.common.Images;
import com.gatar.recipedealer.recipe.RecipeRepository;

/**
 * Imports the starter catalog at startup: a key with no row becomes {@code ready} with the shipped image (cost 0);
 * a key still {@code pending} / {@code failed} gets it too. Ready and blocked keys are left alone (an admin's
 * regeneration or block wins over the shipped file). Runs regardless of the dish image switch: it costs nothing.
 */
@Component
public class DishCatalogImporter {

    private static final Logger log = LoggerFactory.getLogger(DishCatalogImporter.class);

    private final DishCatalog catalog;
    private final JdbcClient jdbc;
    private final BlobStore blobs;
    private final TransactionTemplate tx;
    private final RecipeRepository recipes;

    public DishCatalogImporter(DishCatalog catalog, JdbcClient jdbc, BlobStore blobs, TransactionTemplate tx,
                               RecipeRepository recipes) {
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.blobs = blobs;
        this.tx = tx;
        this.recipes = recipes;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void importOnStartup() {
        try {
            int imported = importCatalog();
            if (imported > 0) {
                log.info("Imported {} dish images from the starter catalog", imported);
            }
        } catch (RuntimeException e) {
            log.error("Importing the dish catalog failed", e);
        }
    }

    /** Returns how many keys got their catalog image. */
    public int importCatalog() {
        int imported = 0;
        for (DishCatalog.Dish dish : catalog.dishes()) {
            boolean due = jdbc.sql("""
                            SELECT NOT EXISTS (SELECT 1 FROM dish_image WHERE dish_key = :key AND status IN ('ready', 'blocked'))""")
                    .param("key", dish.dishKey()).query(Boolean.class).single();
            if (!due) {
                continue;
            }
            BlobRef blob;
            try (InputStream in = catalog.open(dish)) {
                byte[] bytes = in.readAllBytes();
                if (!Images.isWebp(bytes)) {
                    log.warn("Catalog image {} is not WebP, skipped", dish.image());
                    continue;
                }
                blob = blobs.put(new ByteArrayInputStream(bytes));
            } catch (IOException e) {
                log.warn("Cannot store catalog image {}: {}", dish.image(), e.toString());
                continue;
            }
            Boolean done = tx.execute(status -> {
                jdbc.sql("INSERT INTO blob (sha256, size_bytes) VALUES (:sha256, :size) ON CONFLICT (sha256) DO NOTHING")
                        .param("sha256", blob.sha256()).param("size", blob.sizeBytes()).update();
                int rows = jdbc.sql("""
                                INSERT INTO dish_image (dish_key, description, status, source, blob_sha256, media_type, model,
                                                        prompt_version, seed, ready_at)
                                VALUES (:key, :description, 'ready', 'catalog', :sha256, :mediaType, :model, :prompt, :seed, now())
                                ON CONFLICT (dish_key) DO UPDATE SET description = excluded.description, status = 'ready',
                                    source = 'catalog', blob_sha256 = excluded.blob_sha256, media_type = excluded.media_type,
                                    model = excluded.model, prompt_version = excluded.prompt_version, seed = excluded.seed,
                                    next_attempt_at = NULL, error = NULL, ready_at = now()
                                WHERE dish_image.status IN ('pending', 'failed')""")
                        .param("key", dish.dishKey()).param("description", dish.description())
                        .param("sha256", blob.sha256()).param("mediaType", Images.WEBP)
                        .param("model", catalog.model()).param("prompt", catalog.promptVersion())
                        .param("seed", catalog.seed())
                        .update();
                if (rows > 0) {
                    recipes.refreshThumbnailsOfDish(dish.dishKey());
                }
                return rows > 0;
            });
            if (Boolean.TRUE.equals(done)) {
                imported++;
            }
        }
        return imported;
    }
}
