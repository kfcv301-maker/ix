package com.admin.common.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class RegistrationSchema {
    private static final Logger LOG = LoggerFactory.getLogger(RegistrationSchema.class);
    private final JdbcTemplate jdbc;
    private final RegistrationSettings settings;
    private volatile boolean ready;

    RegistrationSchema(JdbcTemplate jdbc, RegistrationSettings settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    @PostConstruct
    void migrate() {
        if (!settings.enabled) return;
        if (!settings.configured()) {
            LOG.warn("Registration is disabled because its email or verification-key settings are incomplete");
            return;
        }
        try {
            // Keep verified email records even when public registration is disabled later.
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS registration_account (
                        user_id INT NOT NULL PRIMARY KEY,
                        email VARCHAR(254) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                        verified_at BIGINT NOT NULL,
                        UNIQUE KEY ux_registration_account_email (email),
                        CONSTRAINT fk_registration_account_user FOREIGN KEY (user_id)
                            REFERENCES `user` (id) ON DELETE CASCADE
                    ) ENGINE=InnoDB
                    """);
            if (!hasUniqueUsername()) {
                try {
                    jdbc.execute("CREATE UNIQUE INDEX ux_registration_user_name ON `user` (`user`)");
                } catch (DataAccessException exception) {
                    // Another process might have completed the same migration.
                    if (!hasUniqueUsername()) throw exception;
                }
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS registration_challenge (
                        email_key BINARY(32) NOT NULL PRIMARY KEY,
                        proof BINARY(32),
                        expires_at BIGINT NOT NULL,
                        sent_at BIGINT NOT NULL,
                        send_window_at BIGINT NOT NULL,
                        send_count INT NOT NULL,
                        attempts INT NOT NULL DEFAULT 0,
                        INDEX idx_registration_challenge_expiry (expires_at)
                    ) ENGINE=InnoDB
                    """);
            ready = true;
        } catch (DataAccessException exception) {
            LOG.warn("Registration is disabled because the registration schema or unique username index could not be prepared");
        }
    }

    private boolean hasUniqueUsername() {
        return !jdbc.queryForList("""
                SELECT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'user' AND non_unique = 0
                GROUP BY index_name HAVING COUNT(*) = 1 AND MAX(column_name) = 'user'
                    AND COUNT(sub_part) = 0
                """, String.class).isEmpty();
    }

    boolean ready() {
        return ready;
    }
}
