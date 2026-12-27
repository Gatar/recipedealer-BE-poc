package com.gatar.recipedealer.plan;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.web.NotFoundException;

/** Things the admin should look at, shown in the dashboard until the admin marks them resolved. */
@Component
public class Alarms {

    /** An AI reservation outlived its job (should not happen: points to a bug). */
    public static final String HANGING_RESERVATION = "hanging_ai_reservation";
    /** Unusually many login e-mails or wrong codes within an hour (an attack on sending or guessing, §4–§5). */
    public static final String LOGIN_TRAFFIC = "login_traffic";

    /** Claude refuses requests: no credit or spend limit reached ({@code llm/CreditAlarm}, which also resolves it). */
    public static final String ANTHROPIC_CREDIT = "anthropic_credit";

    private final JdbcClient jdbc;

    public Alarms(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record AlarmView(UUID alarmId, String kind, UUID householdId, UUID captureId, String message,
                            Instant createdAt, Instant resolvedAt) {
    }

    public void raise(String kind, UUID householdId, UUID captureId, String message) {
        jdbc.sql("""
                        INSERT INTO admin_alarm (id, kind, household_id, capture_id, message)
                        VALUES (:id, :kind, :household, :capture, :message)""")
                .param("id", Ids.newId()).param("kind", kind).param("household", householdId)
                .param("capture", captureId).param("message", message).update();
    }

    /** Open alarms first, then the newest resolved ones; at most {@code max}. */
    public List<AlarmView> list(int max) {
        return jdbc.sql("""
                        SELECT * FROM admin_alarm
                        ORDER BY resolved_at IS NOT NULL, created_at DESC LIMIT :max""")
                .param("max", max)
                .query((rs, n) -> new AlarmView(Jdbc.uuid(rs, "id"), rs.getString("kind"),
                        Jdbc.uuid(rs, "household_id"), Jdbc.uuid(rs, "capture_id"), rs.getString("message"),
                        Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "resolved_at")))
                .list();
    }

    public int open() {
        return jdbc.sql("SELECT count(*) FROM admin_alarm WHERE resolved_at IS NULL").query(Integer.class).single();
    }

    @Transactional
    public void resolve(UUID alarmId) {
        if (jdbc.sql("UPDATE admin_alarm SET resolved_at = coalesce(resolved_at, now()) WHERE id = :id")
                .param("id", alarmId).update() == 0) {
            throw new NotFoundException("alarm " + alarmId + " not found");
        }
    }
}
