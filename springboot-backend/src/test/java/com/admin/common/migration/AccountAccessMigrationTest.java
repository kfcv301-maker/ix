package com.admin.common.migration;

import com.admin.common.constants.AccountAccess;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class AccountAccessMigrationTest {
    @Test
    void removesLegacyLimitsAndQueuesExistingProtocolCleanupWithoutReenablingAccess() {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc = new JdbcTemplate(database);
            jdbc.execute("""
                    CREATE TABLE `user` (id INT PRIMARY KEY, role_id INT, status INT,
                      exp_time BIGINT, flow BIGINT, num INT, flow_reset_time INT, in_flow BIGINT)
                    """);
            jdbc.execute("""
                    CREATE TABLE user_tunnel (id INT PRIMARY KEY, user_id INT, status INT,
                      exp_time BIGINT, flow BIGINT, num INT, flow_reset_time INT, speed_id INT,
                      entry_domain_id BIGINT, tls_policy VARCHAR(16), allow_udp TINYINT,
                      protocol_sync_pending TINYINT, protocol_sync_generation VARCHAR(36),
                      protocol_sync_error VARCHAR(255), protocol_policy_revision BIGINT)
                    """);
            jdbc.update("INSERT INTO `user` VALUES (1,0,1,42,20,3,12,256), (7,1,0,42,0,1,14,512)");
            jdbc.update("INSERT INTO user_tunnel VALUES (9,7,1,42,50,1,14,6,100,'TLS_ONLY',0,0,NULL,NULL,8)");
            var migration = new AccountAccessMigration();
            ReflectionTestUtils.setField(migration, "jdbcTemplate", jdbc);

            migration.migrate();
            String generation = jdbc.queryForObject(
                    "SELECT protocol_sync_generation FROM user_tunnel WHERE id=9", String.class);
            assertNotNull(generation);
            migration.migrate();

            assertEquals(42L, jdbc.queryForObject("SELECT exp_time FROM `user` WHERE id=1", Long.class));
            assertEquals(0, jdbc.queryForObject("SELECT status FROM `user` WHERE id=7", Integer.class));
            assertEquals(512L, jdbc.queryForObject("SELECT in_flow FROM `user` WHERE id=7", Long.class));
            assertEquals(AccountAccess.NO_EXPIRY,
                    jdbc.queryForObject("SELECT exp_time FROM `user` WHERE id=7", Long.class));
            assertEquals(AccountAccess.NO_TRAFFIC_LIMIT_GB,
                    jdbc.queryForObject("SELECT flow FROM user_tunnel WHERE id=9", Long.class));
            assertEquals(AccountAccess.NO_FORWARD_LIMIT,
                    jdbc.queryForObject("SELECT num FROM user_tunnel WHERE id=9", Integer.class));
            assertEquals(100L, jdbc.queryForObject("SELECT entry_domain_id FROM user_tunnel WHERE id=9", Long.class));
            assertNull(jdbc.queryForObject("SELECT speed_id FROM user_tunnel WHERE id=9", Integer.class));
            assertEquals("UNRESTRICTED", jdbc.queryForObject("SELECT tls_policy FROM user_tunnel WHERE id=9", String.class));
            assertEquals(1, jdbc.queryForObject("SELECT protocol_sync_pending FROM user_tunnel WHERE id=9", Integer.class));
            assertEquals(9L, jdbc.queryForObject("SELECT protocol_policy_revision FROM user_tunnel WHERE id=9", Long.class));
            assertEquals(generation, jdbc.queryForObject("SELECT protocol_sync_generation FROM user_tunnel WHERE id=9", String.class));
        } finally {
            database.shutdown();
        }
    }
}
