package com.gatar.recipedealer.llm;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.Mailer;
import com.gatar.recipedealer.plan.AlarmProperties;
import com.gatar.recipedealer.plan.Alarms;
import com.gatar.recipedealer.processing.ProcessingService;

/**
 * The incident "Claude refuses every request because the account has no credit left or reached its spend limit". Told by
 * {@link CreditMonitoringClaudeClient} about every call. The incident is the open {@code admin_alarm} row of kind
 * {@link Alarms#ANTHROPIC_CREDIT} (at most one, V38), so it survives restarts: one mail when it starts, a reminder every
 * {@link #REMINDER_HOURS} hours, one mail when a call works again. {@link CreditPoller} keeps trying while it is open.
 */
@Component
public class CreditAlarm {

    static final int REMINDER_HOURS = 24;

    private static final Logger log = LoggerFactory.getLogger(CreditAlarm.class);
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("d.MM.yyyy HH:mm").withZone(ZoneId.of("Europe/Warsaw"));

    private final JdbcClient jdbc;
    private final Mailer mailer;
    private final AlarmProperties properties;
    private final TransactionTemplate tx;

    public CreditAlarm(JdbcClient jdbc, Mailer mailer, AlarmProperties properties,
                       PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.mailer = mailer;
        this.properties = properties;
        this.tx = new TransactionTemplate(transactions);
        // own transaction: a rollback around the Claude call must not lose the alarm
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public boolean open() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM admin_alarm WHERE kind = :kind AND resolved_at IS NULL)")
                .param("kind", Alarms.ANTHROPIC_CREDIT).query(Boolean.class).single();
    }

    private record Due(Instant since, boolean reminder) {
    }

    /** A call failed because of the account's credit or spend limit ({@link LlmException#outOfCredit()}). */
    void failed(LlmException e) {
        try {
            tx.executeWithoutResult(status -> {
                boolean started = jdbc.sql("""
                                INSERT INTO admin_alarm (id, kind, message) VALUES (:id, :kind, :message)
                                ON CONFLICT (kind) WHERE resolved_at IS NULL AND kind = 'anthropic_credit' DO NOTHING""")
                        .param("id", Ids.newId()).param("kind", Alarms.ANTHROPIC_CREDIT).param("message", message(e))
                        .update() > 0;
                if (started) {
                    log.error("Claude refuses requests: {} (HTTP {}); AI reads no recipes until this is fixed in the "
                            + "Claude Console{}", e.errorType(), e.httpStatus(),
                            properties.mailConfigured() ? "" : " (no mail: ADMIN_ALARM_MAIL_TO is not set)");
                }
                if (properties.mailConfigured()) {
                    due().ifPresent(due -> mailer.send(new Mail(properties.mailTo(), subject(e, due), text(e, due))));
                }
            });
        } catch (RuntimeException broken) {
            log.error("The Anthropic credit alarm could not be recorded", broken);
        }
    }

    /**
     * A call that took {@code took} was answered: ends the incident, unless the call started before it (an answer that
     * was still on its way says nothing about the credit now).
     */
    void succeeded(Duration took) {
        try {
            tx.executeWithoutResult(status -> jdbc.sql("""
                            UPDATE admin_alarm SET resolved_at = now()
                            WHERE kind = :kind AND resolved_at IS NULL
                              AND created_at < clock_timestamp() - make_interval(secs => :took)
                            RETURNING created_at, mailed_at""")
                    .param("kind", Alarms.ANTHROPIC_CREDIT).param("took", took.toNanos() / 1e9)
                    .query((rs, n) -> new Due(Jdbc.instant(rs, "created_at"), rs.getObject("mailed_at") != null))
                    .optional()
                    .ifPresent(ended -> {
                        log.info("Claude answers again: the credit alarm is resolved");
                        if (ended.reminder() && properties.mailConfigured()) {
                            mailer.send(new Mail(properties.mailTo(), "AI w RecipeDealer znowu działa", """
                                    Claude znowu odpowiada, alarm z %s jest zakończony.

                                    %s
                                    """.formatted(TIME.format(ended.since()), waiting())));
                        }
                    }));
        } catch (RuntimeException broken) {
            log.error("The Anthropic credit alarm could not be resolved", broken);
        }
    }

    /** Claims the next mail about the open incident: the first one, or a reminder once the last is old enough. */
    private Optional<Due> due() {
        return jdbc.sql("""
                        UPDATE admin_alarm SET mailed_at = now()
                        WHERE kind = :kind AND resolved_at IS NULL
                          AND (mailed_at IS NULL OR mailed_at <= now() - make_interval(hours => :hours))
                        RETURNING created_at, old.mailed_at IS NOT NULL AS reminder""")
                .param("kind", Alarms.ANTHROPIC_CREDIT).param("hours", REMINDER_HOURS)
                .query((rs, n) -> new Due(Jdbc.instant(rs, "created_at"), rs.getBoolean("reminder"))).optional();
    }

    private static boolean spendLimit(LlmException e) {
        return LlmException.SPEND_LIMIT_REACHED.equals(e.errorType());
    }

    private static String message(LlmException e) {
        return (spendLimit(e) ? "The Anthropic spend limit is reached" : "The Anthropic credit is used up")
                + " (" + e.errorType() + "): AI reads no recipes for any household. Fix it in the Claude Console; the "
                + "alarm ends by itself once a call works again.";
    }

    private static String subject(LlmException e, Due due) {
        return (due.reminder() ? "Przypomnienie: " : "") + (spendLimit(e)
                ? "limit wydatków Anthropic osiągnięty, AI nie czyta przepisów"
                : "skończył się kredyt Anthropic, AI nie czyta przepisów");
    }

    /** What happened, since when, what to do. Never recipe content, keys or the API's own message. */
    private String text(LlmException e, Due due) {
        return """
                Claude odrzuca wszystkie zapytania RecipeDealera od %s (błąd: %s).
                Do czasu naprawy AI nie czyta przepisów w żadnym domu.

                Co zrobić: %s

                %s

                Serwer sam sprawdza co kilkanaście minut, czy Claude znowu odpowiada, i wtedy zamknie alarm i napisze.
                Dopóki to trwa, przypomnienie przychodzi raz na dobę.
                """.formatted(TIME.format(due.since()), e.errorType(), spendLimit(e)
                        ? "podnieś limit wydatków w Claude Console: https://platform.claude.com/spending/spend-limits"
                        : "doładuj kredyt w Claude Console: https://platform.claude.com/spending/billing",
                waiting());
    }

    private String waiting() {
        int waiting = jdbc.sql("SELECT count(*) FROM capture_state WHERE reason = :reason")
                .param("reason", ProcessingService.LLM_UNAVAILABLE).query(Integer.class).single();
        return waiting == 0 ? "Żaden zrzut nie czeka teraz na ponowny odczyt."
                : "Zrzuty nieodczytane z powodu niedostępnego AI: " + waiting + ". Nic nie przepadło, ale serwer nie "
                        + "wznowi ich sam: gdy Claude znowu działa, zaznacz je w panelu admina (karta „Zrzuty”, powód "
                        + "LLM_UNAVAILABLE) i kliknij „Ponownie odczytaj AI”.";
    }
}
