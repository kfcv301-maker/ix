package com.admin.common.shop;

import com.admin.common.utils.AESCrypto;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Slf4j
@Component
class EpaySettingsStore {
    private final JdbcTemplate jdbc;
    private final AESCrypto crypto;
    private volatile boolean ready;

    EpaySettingsStore(JdbcTemplate jdbc, @Value("${jwt-secret}") String secret) {
        this.jdbc = jdbc;
        this.crypto = new AESCrypto(secret + ":shop-epay:settings:v1");
    }

    @PostConstruct
    void initialize() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS relay_shop_gateway_setting (
                        id INT NOT NULL PRIMARY KEY, revision BIGINT NOT NULL, payload TEXT
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            try {
                jdbc.update("""
                        INSERT INTO relay_shop_gateway_setting(id,revision,payload)
                        SELECT 1,0,NULL WHERE NOT EXISTS (SELECT 1 FROM relay_shop_gateway_setting WHERE id=1)
                        """);
            } catch (DuplicateKeyException concurrentStartup) {
                // Another process created the same singleton.
            }
            ready = true;
        } catch (DataAccessException unavailable) {
            log.warn("易支付设置存储未就绪，面板配置暂不可用");
        }
    }

    boolean ready() {
        return ready;
    }

    Stored read() {
        return jdbc.queryForObject("SELECT revision,payload FROM relay_shop_gateway_setting WHERE id=1",
                (row, index) -> new Stored(row.getLong("revision"), row.getString("payload")));
    }

    String decryptSecret(String value) {
        return crypto.decryptString(value);
    }

    String encryptSecret(String value) {
        return crypto.encrypt(value);
    }

    boolean save(long expectedRevision, String json) {
        return jdbc.update("""
                UPDATE relay_shop_gateway_setting SET revision=revision+1,payload=?
                WHERE id=1 AND revision=?
                """, encryptSecret(json), expectedRevision) == 1;
    }

    record Stored(long revision, String payload) {}
}
