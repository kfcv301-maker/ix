package com.admin.common.service;

import com.admin.entity.Node;
import com.admin.mapper.NodeMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;

@Service
public class TrafficPoolEnrollmentService {
    private static final int MAX_MEMBERS = 256;
    private static final int MAX_REPLACEMENT_SCRIPT_BYTES = 16_384;
    private static final String HASH_PATTERN = "[a-f0-9]{64}";
    private static final String KEY_PATTERN = "[A-Za-z0-9_-]{43}";
    private final JdbcTemplate jdbc;
    private final NodeMapper nodes;
    private final NodeGroupService users;
    private final TrafficPoolService pools;
    private final ManagedTrafficPoolService managed;
    private final TransactionTemplate transaction;
    private final SecureRandom random = new SecureRandom();

    public TrafficPoolEnrollmentService(JdbcTemplate jdbc, NodeMapper nodes, NodeGroupService users,
                                        TrafficPoolService pools, ManagedTrafficPoolService managed,
                                        PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.nodes = nodes;
        this.users = users;
        this.pools = pools;
        this.managed = managed;
        this.transaction = new TransactionTemplate(manager);
    }

    public record Settings(String id, long revision, String panelOrigin, String replacementScript, boolean rotateKey) {
        @Override public String toString() { return "PoolEnrollmentSettings[redacted]"; }
    }

    public record View(long revision, String command, String replacementScript) {
        @Override public String toString() { return "PoolEnrollmentView[redacted]"; }
    }

    public View settings(Long user, String id) {
        users.admin(user);
        return view(pools.load(NodeGroupService.id(id), false));
    }

    public View save(Long user, Settings input) {
        users.admin(user);
        String id = NodeGroupService.id(input.id());
        if (input.replacementScript() != null && (input.replacementScript().indexOf('\0') >= 0
                || input.replacementScript().getBytes(StandardCharsets.UTF_8).length > MAX_REPLACEMENT_SCRIPT_BYTES)) {
            throw new IllegalArgumentException("换机脚本最多 16 KB");
        }
        return transaction.execute(status -> {
            users.admin(user);
            TrafficPoolState pool = pools.load(id, true);
            ManagedTrafficPoolService.requireConfigured(pool);
            if (pool.revision != input.revision()) throw new IllegalStateException("流量池设置已更新，请重新打开");
            var secrets = pools.enrollmentCrypto(id);
            var previous = pool.enrollment;
            String origin = previous == null ? input.panelOrigin() : previous.origin();
            ManagedTrafficPoolService.validateOrigin(origin);
            boolean issue = previous == null || input.rotateKey();
            String token = issue ? newKey() : null;
            String encryptedKey = issue ? secrets.encrypt(token) : previous.encryptedKey();
            String keyHash = issue ? AirportSyncState.digest(token) : previous.keyHash();
            String script = input.replacementScript();
            String encryptedScript = script == null ? previous == null ? "" : previous.encryptedReplacementScript()
                    : script.isBlank() ? "" : secrets.encrypt(script);
            pool.enrollment = new TrafficPoolState.Enrollment(origin, encryptedKey, keyHash, encryptedScript);
            pool.revision++;
            pools.persist(pool);
            pools.event(id, input.rotateKey() ? "enrollment_key_rotated" : "enrollment_settings_saved",
                    input.rotateKey() ? "管理员更新了流量池安装密钥" : "管理员保存了流量池接入设置");
            return view(pool);
        });
    }

    public String claim(String poolId, String token, String hostKey, String peer) {
        if (token == null || !token.matches(KEY_PATTERN) || hostKey == null || !hostKey.matches(HASH_PATTERN)) {
            throw new SecurityException("安装授权无效");
        }
        String id = NodeGroupService.id(poolId);
        String tokenHash = AirportSyncState.digest(token);
        authorizedPool(id, tokenHash, false);
        if (peer == null) throw new IllegalArgumentException("无法识别服务器的公网连接地址");
        String ip = ManagedTrafficPoolService.publicIp(peer);
        String hostDigest = AirportSyncState.digest(hostKey);
        return transaction.execute(status -> {
            TrafficPoolState pool = authorizedPool(id, tokenHash, true);
            var config = pool.enrollment;
            ManagedTrafficPoolService.requireConfigured(pool);
            var ids = jdbc.queryForList("SELECT node_id FROM traffic_pool_enrollment WHERE pool_id=? AND host_key_hash=?",
                    Long.class, id, hostDigest);
            if (!ids.isEmpty()) {
                Node existing = nodes.selectById(ids.getFirst());
                if (existing != null) {
                    if (!ip.equals(existing.getServerIp())) {
                        throw new IllegalArgumentException("这台服务器的安装身份已绑定其他公网地址");
                    }
                    return managed.scriptForMember(existing, config.origin());
                }
                jdbc.update("DELETE FROM traffic_pool_enrollment WHERE pool_id=? AND host_key_hash=?", id, hostDigest);
            }

            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM traffic_pool_member WHERE pool_id=?", Long.class, id);
            if (count == null || count >= MAX_MEMBERS) throw new IllegalStateException("流量池已达到自动接入上限");
            Node node = managed.registerScriptMember(pool, ip);
            jdbc.update("INSERT INTO traffic_pool_enrollment(pool_id,host_key_hash,node_id) VALUES(?,?,?)",
                    id, hostDigest, node.getId());
            pools.event(id, "installation_claimed", "服务器 " + ip + " 自动接入");
            return managed.scriptForMember(node, config.origin());
        });
    }

    private TrafficPoolState authorizedPool(String id, String digest, boolean lock) {
        TrafficPoolState pool;
        try {
            pool = pools.load(id, lock);
        } catch (IllegalArgumentException missing) {
            throw new SecurityException("安装授权无效");
        }
        if (pool.enrollment == null || !constantEquals(pool.enrollment.keyHash(), digest)) {
            throw new SecurityException("安装授权无效");
        }
        return pool;
    }

    private View view(TrafficPoolState pool) {
        var config = pool.enrollment;
        if (config == null) return new View(pool.revision, "", "");
        var secrets = pools.enrollmentCrypto(pool.id);
        String token = secrets.decryptString(config.encryptedKey());
        String encryptedScript = config.encryptedReplacementScript();
        return new View(pool.revision, command(config.origin(), pool.id, token),
                encryptedScript == null || encryptedScript.isEmpty() ? "" : secrets.decryptString(encryptedScript));
    }

    private static String command(String origin, String poolId, String token) {
        return "(f=$(mktemp) || exit; trap 'rm -f \"$f\"' EXIT; "
                + "curl -fsS --proto '=https' --retry 3 --connect-timeout 15 --max-time 60 "
                + "'" + origin + "/api/v1/traffic-pool/bootstrap/script' -o \"$f\" && bash \"$f\" "
                + "'" + origin + "' '" + poolId + "' '" + token + "')";
    }

    private String newKey() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean constantEquals(String expected, String supplied) {
        return expected != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                supplied.getBytes(StandardCharsets.US_ASCII));
    }
}
