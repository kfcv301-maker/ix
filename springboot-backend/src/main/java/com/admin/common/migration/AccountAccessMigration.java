package com.admin.common.migration;

import com.admin.common.constants.AccountAccess;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Remove obsolete entitlement limits without changing grants or manual status. */
@Component
@DependsOn("userTunnelUniquenessMigration")
public class AccountAccessMigration {
    @Resource private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void migrate() {
        long expiry = AccountAccess.NO_EXPIRY;
        long traffic = AccountAccess.NO_TRAFFIC_LIMIT_GB;
        int forwards = AccountAccess.NO_FORWARD_LIMIT;
        jdbcTemplate.update("""
                UPDATE `user` SET exp_time = ?, flow = ?, num = ?, flow_reset_time = 0
                WHERE role_id <> 0 AND (exp_time IS NULL OR exp_time <> ? OR flow IS NULL OR flow <> ?
                    OR num IS NULL OR num <> ? OR flow_reset_time IS NULL OR flow_reset_time <> 0)
                """, expiry, traffic, forwards, expiry, traffic, forwards);
        jdbcTemplate.update("""
                UPDATE user_tunnel
                SET tls_policy = 'UNRESTRICTED', allow_udp = 1, protocol_sync_pending = 1,
                    protocol_sync_generation = UUID(), protocol_sync_error = NULL,
                    protocol_policy_revision = protocol_policy_revision + 1
                WHERE tls_policy <> 'UNRESTRICTED' OR allow_udp <> 1
                """);
        jdbcTemplate.update("""
                UPDATE user_tunnel SET exp_time = ?, flow = ?, num = ?, flow_reset_time = 0, speed_id = NULL
                WHERE exp_time IS NULL OR exp_time <> ? OR flow IS NULL OR flow <> ?
                    OR num IS NULL OR num <> ? OR flow_reset_time IS NULL OR flow_reset_time <> 0
                    OR speed_id IS NOT NULL
                """, expiry, traffic, forwards, expiry, traffic, forwards);
    }
}
