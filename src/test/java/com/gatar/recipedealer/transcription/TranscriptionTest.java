package com.gatar.recipedealer.transcription;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockPart;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.gatar.recipedealer.TestLimits;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.household.LlmBudget;
import com.gatar.recipedealer.transcription.TranscriptionClient.TranscriptionException;

/** Speech-to-text for the phone, against a stubbed provider: text back, usage and cost on the household's budget. */
@IntegrationTest
@Import(TranscriptionTest.StubConfiguration.class)
class TranscriptionTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class StubConfiguration {
        @Bean
        @Primary
        StubTranscriptionClient stubTranscriptionClient() {
            return new StubTranscriptionClient();
        }
    }

    /** Answers what the test set up and remembers the calls. */
    static class StubTranscriptionClient implements TranscriptionClient {
        final List<String> calls = new ArrayList<>();
        Result result;
        TranscriptionException failure;

        @Override
        public Result transcribe(Audio audio, String language) throws TranscriptionException {
            calls.add(audio.fileName() + " " + audio.mediaType() + " " + audio.bytes().length + " " + language);
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    static final byte[] AUDIO = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '};

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DeviceTokenService tokens;

    @Autowired
    StubTranscriptionClient stub;

    @Autowired
    LlmBudget budget;

    UUID household;
    String token;

    @BeforeEach
    void setUp() {
        stub.calls.clear();
        stub.failure = null;
        stub.result = new TranscriptionClient.Result("Dwie szklanki mąki, jajko.", "pl", new BigDecimal("60.0"), "voxtral-x");
        household = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, :name)")
                .param("id", household).param("name", "Transkrypcja " + household).update();
        TestLimits.set(jdbc, household, Limit.LLM_BUDGET_USD, 1.00);
        token = tokens.enroll(household, "Transcribe-" + household, "phone").token();
    }

    private MvcTestResult post(MockPart audio, String language) {
        var request = mvc.post().uri("/v1/transcriptions").header(HttpHeaders.AUTHORIZATION, TestAuth.bearer(token))
                .multipart();
        if (audio != null) {
            request = request.part(audio);
        }
        if (language != null) {
            request = request.param("language", language);
        }
        return request.exchange();
    }

    private static MockPart audio(String name, String type, byte[] bytes) {
        MockPart part = new MockPart("audio", name, bytes, MediaType.parseMediaType(type));
        return part;
    }

    @Test
    void returnsTheTextAndChargesTheHousehold() {
        MvcTestResult result = post(audio("reel.m4a", "audio/mp4", AUDIO), "pl");

        assertThat(result).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.text", v -> v.assertThat().isEqualTo("Dwie szklanki mąki, jajko."))
                .hasPathSatisfying("$.language", v -> v.assertThat().isEqualTo("pl"));
        assertThat(stub.calls).containsExactly("audio.m4a audio/mp4 12 pl");
        var row = jdbc.sql("SELECT status, model, audio_bytes, cost_usd FROM transcription WHERE household_id = :h")
                .param("h", household).query().singleRow();
        assertThat(row.get("status")).isEqualTo("succeeded");
        assertThat(row.get("model")).isEqualTo("voxtral-x");
        assertThat(row.get("audio_bytes")).isEqualTo(12L);
        // one minute at 0.0035 USD per minute
        assertThat((BigDecimal) row.get("cost_usd")).isEqualByComparingTo("0.0035");
        assertThat(budget.spent(household)).isEqualByComparingTo("0.0035");
    }

    @Test
    void acceptsVideoAndDetectsTheLanguageWhenNoneIsGiven() {
        assertThat(post(audio("clip.mp4", "video/mp4", AUDIO), null)).hasStatusOk();
        assertThat(stub.calls).containsExactly("audio.mp4 video/mp4 12 null");
    }

    @Test
    void rejectsMissingEmptyOrNonAudioParts() {
        assertThat(post(null, null)).hasStatus(400);
        assertThat(post(audio("a.m4a", "audio/mp4", new byte[0]), null)).hasStatus(400);
        assertThat(post(audio("a.png", "image/png", AUDIO), null)).hasStatus(400);
        assertThat(post(audio("a.m4a", "audio/mp4", AUDIO), "polish")).hasStatus(400);
        assertThat(stub.calls).isEmpty();
    }

    @Test
    void stopsWhenTheBudgetIsUsedUp() {
        TestLimits.set(jdbc, household, Limit.LLM_BUDGET_USD, 0);

        MvcTestResult result = post(audio("reel.m4a", "audio/mp4", AUDIO), null);

        assertThat(result).hasStatus(429).bodyJson()
                .hasPathSatisfying("$.error", v -> v.assertThat().isEqualTo("llm_budget_exceeded"));
        assertThat(stub.calls).isEmpty();
    }

    @Test
    void providerFailuresAreRecordedWithoutCost() {
        stub.failure = new TranscriptionException(TranscriptionException.Kind.UNAVAILABLE, "http_503", "down", null);
        assertThat(post(audio("reel.m4a", "audio/mp4", AUDIO), null)).hasStatus(503).bodyJson()
                .hasPathSatisfying("$.error", v -> v.assertThat().isEqualTo("transcription_unavailable"));

        stub.failure = new TranscriptionException(TranscriptionException.Kind.REJECTED, "http_400", "bad audio", null);
        assertThat(post(audio("reel.m4a", "audio/mp4", AUDIO), null)).hasStatus(422).bodyJson()
                .hasPathSatisfying("$.error", v -> v.assertThat().isEqualTo("transcription_rejected"));

        assertThat(jdbc.sql("SELECT error_type FROM transcription WHERE household_id = :h ORDER BY created_at, error_type")
                .param("h", household).query(String.class).list()).containsExactlyInAnyOrder("http_503", "http_400");
        assertThat(budget.spent(household)).isEqualByComparingTo("0");
    }

    @Test
    void anotherHouseholdIsNotCharged() {
        UUID other = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, :name)")
                .param("id", other).param("name", "Inny " + other).update();

        assertThat(post(audio("reel.m4a", "audio/mp4", AUDIO), null)).hasStatusOk();

        assertThat(budget.spent(other)).isEqualByComparingTo("0");
    }
}
