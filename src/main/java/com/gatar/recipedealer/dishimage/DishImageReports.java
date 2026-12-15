package com.gatar.recipedealer.dishimage;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.Mailer;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

/**
 * Reports of a default dish image from the app (Google Play: offensive AI content must be reportable in the app). A
 * report never changes the image: it is stored, mailed to the admin and shown first in the dashboard until the admin
 * marks the key's reports resolved (blocking resolves them too). One open report per device and key; limits per
 * device and household within 24 h; at most {@link #MAILS_PER_DAY} mails a day, the rest only in the dashboard.
 */
@Service
public class DishImageReports {

    private static final Logger log = LoggerFactory.getLogger(DishImageReports.class);

    public static final int MAX_COMMENT = 500;
    static final int PER_DEVICE_DAY = 5;
    static final int PER_HOUSEHOLD_DAY = 20;
    static final int MAILS_PER_DAY = 20;
    static final int RETENTION_DAYS = 90;

    private final JdbcClient jdbc;
    private final Mailer mailer;
    private final DishImageProperties properties;

    public DishImageReports(JdbcClient jdbc, Mailer mailer, DishImageProperties properties) {
        this.jdbc = jdbc;
        this.mailer = mailer;
        this.properties = properties;
    }

    /** What the device reported: the key and whether it was a new report (false = an open one existed). */
    public record Reported(String dishKey, boolean created) {
    }

    /**
     * Reports the sketch the recipe shows now. 404 for a recipe of another household or a deleted one, 409
     * {@code no_dish_image} when its thumbnail is not a sketch, 429 {@code too_many_reports} over the limits.
     */
    @Transactional
    public Reported report(DevicePrincipal device, UUID recipeId, String comment) {
        String text = comment == null ? null : comment.strip();
        if (text != null && text.isEmpty()) {
            text = null;
        }
        if (text != null && text.length() > MAX_COMMENT) {
            throw ApiException.badRequest("comment is longer than " + MAX_COMMENT + " characters");
        }
        // the household row lock serializes the limit checks of one household
        jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", device.householdId())
                .query(UUID.class).single();
        List<Object[]> shown = jdbc.sql("""
                        SELECT r.title, rd.dish_key, di.blob_sha256 FROM recipe r
                        LEFT JOIN recipe_dish rd ON rd.recipe_id = r.id
                        LEFT JOIN dish_image di ON di.dish_key = rd.dish_key AND di.blob_sha256 = r.thumbnail_blob
                        WHERE r.id = :id AND r.household_id = :household AND r.deleted_at IS NULL
                          AND r.merged_into IS NULL""")
                .param("id", recipeId).param("household", device.householdId())
                .query((rs, n) -> new Object[] {rs.getString("title"), rs.getString("dish_key"), rs.getString("blob_sha256")})
                .list();
        if (shown.isEmpty()) {
            throw new NotFoundException("recipe " + recipeId + " not found");
        }
        String title = (String) shown.getFirst()[0];
        String key = (String) shown.getFirst()[1];
        String blob = (String) shown.getFirst()[2];
        if (key == null || blob == null) {
            throw ApiException.conflict("no_dish_image", "the recipe does not show a generated dish image");
        }
        boolean open = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM dish_image_report
                                       WHERE device_id = :device AND dish_key = :key AND resolved_at IS NULL)""")
                .param("device", device.deviceId()).param("key", key).query(Boolean.class).single();
        if (open) {
            return new Reported(key, false);
        }
        int byDevice = count("device_id", device.deviceId());
        int byHousehold = count("household_id", device.householdId());
        if (byDevice >= PER_DEVICE_DAY || byHousehold >= PER_HOUSEHOLD_DAY) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_reports",
                    "too many dish image reports, try again tomorrow");
        }
        int today = jdbc.sql("SELECT count(*) FROM dish_image_report WHERE created_at > now() - interval '24 hours'")
                .query(Integer.class).single();
        jdbc.sql("""
                        INSERT INTO dish_image_report (id, dish_key, blob_sha256, household_id, device_id, recipe_id, comment)
                        VALUES (:id, :key, :blob, :household, :device, :recipe, :comment)""")
                .param("id", Ids.newId()).param("key", key).param("blob", blob)
                .param("household", device.householdId()).param("device", device.deviceId())
                .param("recipe", recipeId).param("comment", text).update();
        log.info("Dish image {} reported by device {}", key, device.deviceId());
        if (today < MAILS_PER_DAY) {
            mailer.send(mail(key, title, text));
        } else {
            log.warn("Dish image report of {} not mailed: {} reports within 24 h", key, today);
        }
        return new Reported(key, true);
    }

    private int count(String column, UUID id) {
        return jdbc.sql("SELECT count(*) FROM dish_image_report WHERE " + column + " = :id"
                        + " AND created_at > now() - interval '24 hours'")
                .param("id", id).query(Integer.class).single();
    }

    private Mail mail(String key, String title, String comment) {
        String text = """
                Ktoś zgłosił ilustrację AI dania „%s” (przepis „%s”).

                Komentarz: %s

                Zgłoszenie czeka w panelu admina, karta „Obrazki dań” (na samej górze): „Rozpatrzono”, „Nowy obrazek”
                albo „Zablokuj”.
                """.formatted(key, title == null ? "–" : title, comment == null ? "(brak)" : comment);
        return new Mail(properties.reportMailTo(), "Zgłoszona ilustracja: " + key, text);
    }

    /** An open report as the dashboard shows it. */
    public record OpenReport(UUID id, String comment, String householdName, String recipeTitle, Instant createdAt,
                             boolean currentImage) {
    }

    /** Open reports per key, newest first. */
    public Map<String, List<OpenReport>> open() {
        record Row(String key, OpenReport report) {
        }
        return jdbc.sql("""
                        SELECT r.id, r.dish_key, r.comment, h.name AS household_name, rc.title AS recipe_title,
                               r.created_at, r.blob_sha256 IS NOT DISTINCT FROM di.blob_sha256 AS current_image
                        FROM dish_image_report r
                        JOIN household h ON h.id = r.household_id
                        LEFT JOIN recipe rc ON rc.id = r.recipe_id
                        LEFT JOIN dish_image di ON di.dish_key = r.dish_key
                        WHERE r.resolved_at IS NULL
                        ORDER BY r.created_at DESC""")
                .query((rs, n) -> new Row(rs.getString("dish_key"), new OpenReport(rs.getObject("id", UUID.class),
                        rs.getString("comment"), rs.getString("household_name"), rs.getString("recipe_title"),
                        Jdbc.instant(rs, "created_at"), rs.getBoolean("current_image"))))
                .list().stream()
                .collect(Collectors.groupingBy(Row::key, LinkedHashMap::new,
                        Collectors.mapping(Row::report, Collectors.toList())));
    }

    /** Marks every open report of the key resolved; returns how many. */
    public int resolve(String dishKey) {
        return jdbc.sql("UPDATE dish_image_report SET resolved_at = now() WHERE dish_key = :key AND resolved_at IS NULL")
                .param("key", dishKey).update();
    }

    public int openCount() {
        return jdbc.sql("SELECT count(DISTINCT dish_key) FROM dish_image_report WHERE resolved_at IS NULL")
                .query(Integer.class).single();
    }

    @Scheduled(fixedDelayString = "${recipedealer.dish-images.report-cleanup-interval:1h}", initialDelayString = "4m")
    public void scheduledCleanup() {
        int deleted = jdbc.sql("""
                        DELETE FROM dish_image_report
                        WHERE resolved_at < now() - make_interval(days => :days)""")
                .param("days", RETENTION_DAYS).update();
        if (deleted > 0) {
            log.info("Deleted {} resolved dish image report(s) older than {} days", deleted, RETENTION_DAYS);
        }
    }
}
