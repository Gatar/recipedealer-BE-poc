package com.gatar.recipedealer.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Switches the admin flips in the dashboard without a deployment ({@code server_setting}). */
@Component
public class ServerSettings {

    /** "true": logins by e-mail code are off (§4: emergency switch against an attack on sending). */
    public static final String EMAIL_LOGIN_DISABLED = "email_login_disabled";

    private final JdbcClient jdbc;

    public ServerSettings(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean emailLoginDisabled() {
        return jdbc.sql("SELECT value FROM server_setting WHERE name = :name").param("name", EMAIL_LOGIN_DISABLED)
                .query(String.class).optional().map("true"::equals).orElse(false);
    }

    @Transactional
    public void setEmailLoginDisabled(boolean disabled, String changedBy) {
        jdbc.sql("""
                        INSERT INTO server_setting (name, value, changed_by) VALUES (:name, :value, :by)
                        ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, changed_at = now(),
                                                         changed_by = EXCLUDED.changed_by""")
                .param("name", EMAIL_LOGIN_DISABLED).param("value", Boolean.toString(disabled)).param("by", changedBy)
                .update();
    }
}
