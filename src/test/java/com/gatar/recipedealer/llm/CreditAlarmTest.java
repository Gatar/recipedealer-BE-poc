package com.gatar.recipedealer.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.TestCaptures;
import com.gatar.recipedealer.TestMail;
import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.Mailer;
import com.gatar.recipedealer.plan.AlarmProperties;
import com.gatar.recipedealer.processing.JobWorker;
import com.jayway.jsonpath.JsonPath;

/** One alarm and one mail per incident of used-up credit, reminders, and the end once Claude answers again. */
@IntegrationTest
@TestPropertySource(properties = {"recipedealer.llm.api-key=test-key",
        "recipedealer.alarms.mail-to=" + CreditAlarmTest.ADMIN})
@Import(CreditAlarmTest.Config.class)
class CreditAlarmTest {

    static final String ADMIN = "alarm@example.org";
    static final String HAIKU = "claude-haiku-5-5";

    /** The stub behind the monitoring client, as the real client is in {@link LlmConfig}. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Config {

        @Bean
        StubClaudeClient stubClaudeClient() {
            return new StubClaudeClient();
        }

        @Bean
        @Primary
        ClaudeClient monitoredStub(StubClaudeClient stub, CreditAlarm alarm) {
            return new CreditMonitoringClaudeClient(stub, alarm);
        }
    }

    @Autowired
    StubClaudeClient stub;

    @Autowired
    ClaudeClient claude;

    @Autowired
    CreditAlarm alarm;

    @Autowired
    LlmProperties llm;

    @Autowired
    Mailer mailer;

    @Autowired
    TestMail mail;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JobWorker worker;

    int mailsBefore;

    @BeforeEach
    @AfterEach
    void clean() {
        worker.drain();
        stub.reset();
        jdbc.sql("DELETE FROM admin_alarm WHERE kind = 'anthropic_credit'").update();
        mailsBefore = mail.to(ADMIN).size();
    }

    private static LlmException credit() {
        return StubClaudeClient.error(LlmException.Kind.UNAVAILABLE, LlmException.CREDIT_EXHAUSTED, 400);
    }

    private static ClaudeClient.Response pong() {
        return StubClaudeClient.response(HAIKU, "max_tokens", "", 8, 0, 0, 0);
    }

    private void ping(Object outcome) {
        stub.willAnswer("ping:" + HAIKU, outcome);
        try {
            claude.ping(HAIKU);
        } catch (LlmException e) {
            assertThat(e).isSameAs(outcome);
        }
    }

    private Mail newMail(int n) {
        return mail.await(ADMIN, mailsBefore + n);
    }

    /** Mails leave on another thread: give a wrong one the time to show up. */
    private void assertMails(int n) throws InterruptedException {
        if (n > 0) {
            newMail(n);
        }
        Thread.sleep(200);
        assertThat(mail.to(ADMIN)).hasSize(mailsBefore + n);
    }

    private List<Map<String, Object>> alarms() {
        return jdbc.sql("""
                SELECT resolved_at IS NOT NULL AS resolved, mailed_at IS NOT NULL AS mailed, message FROM admin_alarm
                WHERE kind = 'anthropic_credit' ORDER BY created_at""").query().listOfRows();
    }

    private void age(String column, int hours) {
        jdbc.sql("UPDATE admin_alarm SET " + column + " = " + column + " - make_interval(hours => :hours) "
                + "WHERE kind = 'anthropic_credit' AND resolved_at IS NULL").param("hours", hours).update();
    }

    @Test
    void aCaptureThatMeetsUsedUpCreditRaisesOneAlarmAndOneMailWithoutItsContent() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String token = TestAuth.enroll(mvc, "Kredyt", "phone");
        stub.willAnswer(HAIKU, credit(), credit());
        UUID first = null;
        for (int i = 0; i < 2; i++) {
            var capture = TestCaptures.webCapture(UUID.randomUUID(), "https://kredyt-" + suffix + ".pl/" + i,
                    "Tajna szarlotka " + suffix + i);
            capture.withObject("recipe").putArray("stepGroups");
            UUID id = TestCaptures.upload(mvc, token, capture);
            first = first == null ? id : first;
            assertThat(TestCaptures.resolve(mvc, token, id, "{\"action\":\"NEW\"}")).hasStatusOk();
            worker.drain();
        }

        assertMails(1);
        assertThat(newMail(1).subject()).isEqualTo("skończył się kredyt Anthropic, AI nie czyta przepisów");
        assertThat(newMail(1).text()).contains("credit_exhausted", "https://platform.claude.com/spending/billing")
                .doesNotContain("szarlotka", suffix, "test-key");
        assertThat(alarms()).singleElement().satisfies(a -> assertThat(a).containsEntry("resolved", false)
                .containsEntry("mailed", true));
        String shown = TestAuth.body(mvc.get().uri("/v1/admin/alarms").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .exchange());
        assertThat(JsonPath.<List<Object>>read(shown, "$[?(@.kind == 'anthropic_credit' && @.resolvedAt == null)]")).hasSize(1);
        // the capture is kept and can be read again
        assertThat(jdbc.sql("SELECT status || ' ' || reason FROM capture_state WHERE capture_id = :id").param("id", first)
                .query(String.class).single()).isEqualTo("needs_attention LLM_UNAVAILABLE");

        ping(pong());
        assertMails(2);
        assertThat(newMail(2).text()).contains("Zrzuty nieodczytane").contains("LLM_UNAVAILABLE");

        stub.willAnswer(HAIKU, StubClaudeClient.recipe(HAIKU, "Szarlotka po doładowaniu " + suffix, 100, 0, 0, 100));
        assertThat(mvc.post().uri("/v1/admin/llm-extractions").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType("application/json").content("{\"captureIds\": [\"" + first + "\"]}")).hasStatus(202);
        worker.drain();
        assertThat(jdbc.sql("SELECT status FROM capture_state WHERE capture_id = :id").param("id", first)
                .query(String.class).single()).isEqualTo("done");
    }

    @Test
    void callsFailingAtTheSameTimeMakeOneIncident() throws Exception {
        try (var threads = Executors.newFixedThreadPool(8)) {
            Callable<Void> failure = () -> {
                alarm.failed(credit());
                return null;
            };
            for (var done : threads.invokeAll(java.util.Collections.nCopies(16, failure))) {
                done.get();
            }
        }

        assertThat(alarms()).hasSize(1);
        assertMails(1);
    }

    @Test
    void anOpenIncidentIsRemindedOfOnceADay() throws Exception {
        ping(credit());
        assertMails(1);
        age("mailed_at", 23);
        ping(credit());
        assertMails(1);

        age("mailed_at", 1);
        ping(credit());
        ping(credit());

        assertMails(2);
        assertThat(newMail(2).subject()).startsWith("Przypomnienie: ");
        assertThat(alarms()).hasSize(1);
    }

    @Test
    void anAnswerEndsTheIncidentAndTheNextFailureStartsANewOne() throws Exception {
        ping(credit());
        assertMails(1);

        ping(pong());
        ping(pong());

        assertMails(2);
        assertThat(newMail(2).subject()).isEqualTo("AI w RecipeDealer znowu działa");
        assertThat(alarms()).singleElement().satisfies(a -> assertThat(a).containsEntry("resolved", true));

        ping(credit());
        assertMails(3);
        assertThat(alarms()).hasSize(2);
    }

    @Test
    void anAnswerToACallFromBeforeTheIncidentDoesNotEndIt() {
        alarm.failed(credit());

        alarm.succeeded(Duration.ofMinutes(2));

        assertThat(alarm.open()).isTrue();
    }

    @Test
    void otherErrorsRaiseNothing() throws Exception {
        ping(StubClaudeClient.error(LlmException.Kind.UNAVAILABLE, "authentication_error", 401));
        ping(StubClaudeClient.error(LlmException.Kind.TRANSIENT, "overloaded_error", 529));

        assertThat(alarms()).isEmpty();
        assertMails(0);
    }

    @Test
    void aReachedSpendLimitPointsToTheLimitNotToTheCredit() {
        ping(StubClaudeClient.error(LlmException.Kind.UNAVAILABLE, LlmException.SPEND_LIMIT_REACHED, 400));

        assertThat(newMail(1).subject()).startsWith("limit wydatków Anthropic");
        assertThat(newMail(1).text()).contains("/spending/spend-limits").doesNotContain("doładuj");
    }

    @Test
    void withoutAnAddressThereIsOnlyTheDashboardAlarmAndTheMailFollowsOnceItIsSet() throws Exception {
        new CreditAlarm(jdbc, mailer, new AlarmProperties(""), transactions).failed(credit());

        assertThat(alarms()).singleElement().satisfies(a -> assertThat(a).containsEntry("mailed", false));
        assertMails(0);

        ping(credit());
        assertMails(1);
        assertThat(newMail(1).subject()).doesNotContain("Przypomnienie");
    }

    @Test
    void aRollbackAroundTheCallKeepsTheAlarm() throws Exception {
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            alarm.failed(credit());
            throw new IllegalStateException("rolled back");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(alarm.open()).isTrue();
        assertMails(1);
    }

    @Test
    void thePollerAsksClaudeOnlyDuringAnIncident() {
        var poller = new CreditPoller(claude, alarm, llm);
        poller.poll();
        assertThat(stub.pings).isEmpty();

        alarm.failed(credit());
        stub.willAnswer("ping:" + HAIKU, credit(), pong());
        poller.poll();
        assertThat(alarm.open()).isTrue();
        poller.poll();
        assertThat(alarm.open()).isFalse();
        poller.poll();
        assertThat(stub.pings).hasSize(2);
    }
}
