package com.gatar.recipedealer.household;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.gatar.recipedealer.IntegrationTest;

/**
 * V19 on a database that already has data (the shared test database is migrated while empty): every existing row
 * goes to the default household, also the immutable captures, whose trigger is on again afterwards.
 */
@IntegrationTest
class HouseholdMigrationTest {

    private static final String SHA = "a".repeat(64);

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JdbcClient shared;

    @Test
    void existingRowsMoveToTheDefaultHousehold() {
        String database = "v19_" + UUID.randomUUID().toString().replace("-", "");
        shared.sql("CREATE DATABASE " + database).update();
        String url = postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/" + database);
        var dataSource = new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
        Flyway flyway = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("18").load();
        flyway.migrate();

        JdbcClient jdbc = JdbcClient.create(dataSource);
        UUID user = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID capture = UUID.randomUUID();
        UUID recipe = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, name) VALUES (:id, 'Ania')").param("id", user).update();
        jdbc.sql("INSERT INTO device_token (id, user_id, device_name, token_hash) VALUES (:id, :user, 'Pixel', '\\x01')")
                .param("id", device).param("user", user).update();
        jdbc.sql("INSERT INTO blob (sha256, size_bytes) VALUES (:sha, 1)").param("sha", SHA).update();
        jdbc.sql("""
                        INSERT INTO capture (id, user_id, device_id, schema_version, body_sha256, body, source_type)
                        VALUES (:id, :user, :device, 1, :sha, '{}', 'WEB')""")
                .param("id", capture).param("user", user).param("device", device).param("sha", SHA).update();
        jdbc.sql("INSERT INTO recipe (id) VALUES (:id)").param("id", recipe).update();
        jdbc.sql("""
                        INSERT INTO recipe_key (kind, value, raw_value, normalizer_version, recipe_id, capture_id)
                        VALUES ('CANONICAL_URL', 'https://a.pl/x', 'https://a.pl/x', 1, :recipe, :capture)""")
                .param("recipe", recipe).param("capture", capture).update();
        jdbc.sql("INSERT INTO tag_category (name, title, position) VALUES ('meal', 'Posiłek', 0)").update();
        jdbc.sql("INSERT INTO tag (category, name, title, position) VALUES ('meal', 'dinner', 'Obiad', 0)").update();
        jdbc.sql("INSERT INTO recipe_tag (recipe_id, category, tag) VALUES (:recipe, 'meal', 'dinner')")
                .param("recipe", recipe).update();
        jdbc.sql("INSERT INTO user_photo (blob_sha256, width, height, device_id) VALUES (:sha, 1, 1, :device)")
                .param("sha", SHA).param("device", device).update();

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        for (String table : new String[] {"person", "capture", "recipe", "recipe_key", "tag_category", "tag",
                "recipe_tag", "user_photo"}) {
            assertThat(jdbc.sql("SELECT DISTINCT household_id FROM " + table).query(UUID.class).list()).as(table)
                    .containsExactly(Households.DEFAULT_ID);
        }
        // V19 made every user an owner; V28 keeps that as former_owner (may claim the household)
        assertThat(jdbc.sql("SELECT former_owner FROM person").query(Boolean.class).single()).isTrue();
        assertThatThrownBy(() -> jdbc.sql("UPDATE capture SET source_url = 'x'").update())
                .hasMessageContaining("capture rows are immutable");

        shared.sql("DROP DATABASE " + database + " WITH (FORCE)").update();
    }

    /** V26: today's per-household limits become overrides; the default household gets no limits at all. */
    @Test
    void limitsBecomeOverrides() {
        String database = "v26_" + UUID.randomUUID().toString().replace("-", "");
        shared.sql("CREATE DATABASE " + database).update();
        String url = postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/" + database);
        var dataSource = new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("25").load().migrate();

        JdbcClient jdbc = JdbcClient.create(dataSource);
        UUID limited = UUID.randomUUID();
        UUID unlimited = UUID.randomUUID();
        jdbc.sql("INSERT INTO household (id, name, recipe_limit, llm_budget_usd) VALUES (:id, 'A', 7, 2.50)")
                .param("id", limited).update();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, 'B')").param("id", unlimited).update();

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        assertThat(overrides(jdbc, Households.DEFAULT_ID)).hasSize(7).allSatisfy(row -> assertThat(row).endsWith("=null"));
        assertThat(overrides(jdbc, limited)).containsExactly("llm_budget_usd=2.50", "recipes=7.00");
        assertThat(overrides(jdbc, unlimited)).containsExactly("llm_budget_usd=null", "recipes=null");
        assertThat(jdbc.sql("SELECT name || '=' || value FROM new_household_limit ORDER BY name").query(String.class).list())
                .containsExactly("llm_budget_usd=1.00", "recipes=40.00");

        shared.sql("DROP DATABASE " + database + " WITH (FORCE)").update();
    }

    /** Recipe, capture and photo tables V28 must leave byte for byte as they are (docs/accounts-simplification.md §11). */
    private static final String[] UNTOUCHED = {"recipe", "recipe_key", "recipe_revision", "recipe_tag", "tag",
            "tag_category", "capture", "capture_attachment", "capture_state", "capture_resolution", "processing_run",
            "user_photo", "dish_photo", "pdf_image", "web_image", "blob", "ai_ledger", "recipe_lock"};

    /**
     * V28 on a copy of today's accounts: users become persons with the same ids (owners marked as former owners, no
     * household owner yet), devices keep their tokens and have no restore secret, password-era tables go, and the
     * recipe, capture and photo tables keep their checksums.
     */
    @Test
    void accountsRebuildKeepsHouseholdDataAndTokens() {
        String database = "v28_" + UUID.randomUUID().toString().replace("-", "");
        shared.sql("CREATE DATABASE " + database).update();
        String url = postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/" + database);
        var dataSource = new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("27").load().migrate();

        JdbcClient jdbc = JdbcClient.create(dataSource);
        UUID owner = UUID.randomUUID();
        UUID member = UUID.randomUUID();
        UUID deleted = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID capture = UUID.randomUUID();
        UUID recipe = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO app_user (id, name, household_id, role, email, password_hash)
                        VALUES (:id, 'Bartek', :household, 'owner', 'bartek@example.org', 'x')""")
                .param("id", owner).param("household", Households.DEFAULT_ID).update();
        jdbc.sql("INSERT INTO app_user (id, name, household_id, role) VALUES (:id, 'Ania', :household, 'member')")
                .param("id", member).param("household", Households.DEFAULT_ID).update();
        jdbc.sql("""
                        INSERT INTO app_user (id, name, household_id, role, deleted_at)
                        VALUES (:id, NULL, :household, 'owner', now())""")
                .param("id", deleted).param("household", Households.DEFAULT_ID).update();
        jdbc.sql("INSERT INTO device_token (id, user_id, device_name, token_hash) VALUES (:id, :user, 'Pixel', '\\x01')")
                .param("id", device).param("user", member).update();
        jdbc.sql("INSERT INTO blob (sha256, size_bytes) VALUES (:sha, 1)").param("sha", SHA).update();
        jdbc.sql("""
                        INSERT INTO capture (id, user_id, device_id, schema_version, body_sha256, body, source_type,
                                             household_id)
                        VALUES (:id, :user, :device, 1, :sha, '{"a": 1}', 'WEB', :household)""")
                .param("id", capture).param("user", member).param("device", device).param("sha", SHA)
                .param("household", Households.DEFAULT_ID).update();
        jdbc.sql("INSERT INTO recipe (id, household_id, title) VALUES (:id, :household, 'Bigos')")
                .param("id", recipe).param("household", Households.DEFAULT_ID).update();
        jdbc.sql("""
                        INSERT INTO recipe_key (kind, value, raw_value, normalizer_version, recipe_id, capture_id,
                                                household_id)
                        VALUES ('CANONICAL_URL', 'https://a.pl/x', 'https://a.pl/x', 1, :recipe, :capture, :household)""")
                .param("recipe", recipe).param("capture", capture).param("household", Households.DEFAULT_ID).update();
        jdbc.sql("""
                        INSERT INTO user_photo (blob_sha256, width, height, device_id, household_id)
                        VALUES (:sha, 1, 1, :device, :household)""")
                .param("sha", SHA).param("device", device).param("household", Households.DEFAULT_ID).update();
        jdbc.sql("""
                        INSERT INTO household_invitation (id, household_id, code_hash, created_by, expires_at)
                        VALUES (:id, :household, '\\x02', :owner, now() + interval '1 day')""")
                .param("id", UUID.randomUUID()).param("household", Households.DEFAULT_ID).param("owner", owner).update();
        jdbc.sql("""
                        INSERT INTO login_code (id, user_id, code_hash, created_by, expires_at)
                        VALUES (:id, :user, '\\x03', :owner, now() + interval '1 day')""")
                .param("id", UUID.randomUUID()).param("user", member).param("owner", owner).update();
        var before = checksums(jdbc);

        // V28 alone: later migrations may add columns (V29 sample_pack), which changes the row text, not the data
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("28").load().migrate();

        assertThat(checksums(jdbc)).isEqualTo(before);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        assertThat(jdbc.sql("SELECT id::text || '=' || former_owner FROM person ORDER BY name NULLS LAST")
                .query(String.class).list())
                .containsExactly(member + "=false", owner + "=true", deleted + "=false");
        assertThat(jdbc.sql("SELECT owner_person_id FROM household WHERE id = :id").param("id", Households.DEFAULT_ID)
                .query(UUID.class).optional()).isEmpty();
        assertThat(jdbc.sql("""
                        SELECT token_hash = '\\x01' AND restore_secret_hash IS NULL AND revoked_at IS NULL
                        FROM device_token WHERE id = :id""").param("id", device).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM information_schema.tables
                        WHERE table_name IN ('login_code', 'household_invitation', 'app_user')""")
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM information_schema.columns
                        WHERE table_name = 'person' AND column_name IN ('password_hash', 'email', 'role')""")
                .query(Long.class).single()).isZero();

        shared.sql("DROP DATABASE " + database + " WITH (FORCE)").update();
    }

    private static java.util.Map<String, String> checksums(JdbcClient jdbc) {
        var sums = new java.util.TreeMap<String, String>();
        for (String table : UNTOUCHED) {
            boolean exists = jdbc.sql("SELECT to_regclass(:t) IS NOT NULL").param("t", table)
                    .query(Boolean.class).single();
            assertThat(exists).as(table).isTrue();
            sums.put(table, jdbc.sql("SELECT coalesce(md5(string_agg(t::text, ',' ORDER BY t::text)), '-') FROM "
                    + table + " t").query(String.class).single() + "/"
                    + jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single());
        }
        return sums;
    }

    private static java.util.List<String> overrides(JdbcClient jdbc, UUID household) {
        return jdbc.sql("""
                        SELECT name || '=' || coalesce(CAST(value AS text), 'null') FROM household_limit
                        WHERE household_id = :id ORDER BY name""")
                .param("id", household).query(String.class).list();
    }
}
