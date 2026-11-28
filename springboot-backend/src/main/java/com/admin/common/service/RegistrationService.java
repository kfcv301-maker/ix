package com.admin.common.service;

import com.admin.common.dto.UserDto;
import com.admin.common.constants.AccountAccess;
import com.admin.common.lang.R;
import com.admin.common.security.RegistrationLimiter;
import com.admin.service.UserService;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RegistrationService {
    private static final Logger LOG = LoggerFactory.getLogger(RegistrationService.class);
    private static final long VALIDITY = Duration.ofMinutes(10).toMillis();
    private static final long COOLDOWN = Duration.ofMinutes(1).toMillis();
    private static final long SEND_WINDOW = Duration.ofHours(1).toMillis();
    private static final int MAX_ATTEMPTS = 5;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_.-]{3,32}");
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String GENERIC_SEND = "如果该邮箱可用于注册，验证码将发送到邮箱";
    private static final String INVALID_CODE = "验证码错误或已失效，请重新获取";
    private static final String REGISTRATION_CONFLICT = "无法完成注册，请检查用户名并重试";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RegistrationSettings settings;
    private final RegistrationSchema schema;
    private final RegistrationMailSender mail;
    private final RegistrationLimiter limiter;
    private final UserService users;
    private final Clock clock;
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(24), task -> {
                Thread thread = new Thread(task, "registration-mail");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    RegistrationService(JdbcTemplate jdbc, PlatformTransactionManager txManager, RegistrationSettings settings,
                        RegistrationSchema schema, RegistrationMailSender mail, RegistrationLimiter limiter,
                        UserService users) {
        this(jdbc, txManager, settings, schema, mail, limiter, users, Clock.systemUTC());
    }

    RegistrationService(JdbcTemplate jdbc, PlatformTransactionManager txManager, RegistrationSettings settings,
                        RegistrationSchema schema, RegistrationMailSender mail, RegistrationLimiter limiter,
                        UserService users, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(txManager);
        this.settings = settings;
        this.schema = schema;
        this.mail = mail;
        this.limiter = limiter;
        this.users = users;
        this.clock = clock;
    }

    public boolean enabled() {
        return schema.ready();
    }

    public R requestCode(String address, HttpServletRequest request) {
        if (!enabled()) return R.err("自助注册暂未开放");
        String email = RegistrationSettings.normalizeEmail(address);
        if (email == null) return R.err("请输入有效的邮箱地址");
        if (limiter.allowSend(email, request)) {
            try {
                delivery.execute(() -> deliver(email));
            } catch (RejectedExecutionException ignored) {
                // A full queue must not block request threads or distinguish recipient state.
            }
        }
        return R.ok(GENERIC_SEND);
    }

    void deliver(String email) {
        try {
            if (registeredEmail(email)) return;
            String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
            byte[] key = emailKey(email);
            long now = clock.millis();
            int issued = jdbc.update("""
                    INSERT IGNORE INTO registration_challenge
                        (email_key, expires_at, sent_at, send_window_at, send_count, attempts)
                    VALUES (?, 0, ?, ?, 1, 0)
                    """, key, now, now);
            if (issued == 0) {
                long windowCutoff = now - SEND_WINDOW;
                issued = jdbc.update("""
                        UPDATE registration_challenge
                        SET sent_at = ?,
                            send_count = CASE WHEN send_window_at <= ? THEN 1 ELSE send_count + 1 END,
                            send_window_at = CASE WHEN send_window_at <= ? THEN ? ELSE send_window_at END
                        WHERE email_key = ? AND sent_at <= ? AND (send_window_at <= ? OR send_count < 3)
                        """, now, windowCutoff, windowCutoff, now, key, now - COOLDOWN, windowCutoff);
            }
            if (issued == 1) {
                // A transient SMTP failure must keep the previous proof usable.
                mail.sendCode(email, code);
                jdbc.update("""
                        UPDATE registration_challenge SET proof = ?, expires_at = ?, attempts = 0
                        WHERE email_key = ? AND sent_at = ?
                        """, proof(email, code), clock.millis() + VALIDITY, key, now);
            }
        } catch (RuntimeException exception) {
            LOG.warn("Registration email could not be prepared or delivered ({})", exception.getClass().getSimpleName());
        }
    }

    public R complete(String address, String code, String username, String password, HttpServletRequest request) {
        if (!enabled()) return R.err("自助注册暂未开放");
        String email = RegistrationSettings.normalizeEmail(address);
        if (email == null || code == null || !CODE.matcher(code).matches()) return R.err(INVALID_CODE);
        if (username == null || !USERNAME.matcher(username).matches()) {
            return R.err("用户名须为 3 至 32 位字母、数字、点、下划线或连字符");
        }
        if (password == null || password.length() < 12 || password.length() > 512) {
            return R.err("密码长度必须为 12 到 512 位");
        }
        if (!limiter.allowRegistration(email, request)) return R.err(429, "请求过于频繁，请稍后重试");
        try {
            return transaction.execute(status -> completeLocked(email, code, username, password));
        } catch (RegistrationConflict exception) {
            return R.err(REGISTRATION_CONFLICT);
        } catch (DataAccessException exception) {
            LOG.warn("Registration transaction rolled back ({})", exception.getClass().getSimpleName());
            return R.err(REGISTRATION_CONFLICT);
        }
    }

    private R completeLocked(String email, String code, String username, String password) {
        byte[] key = emailKey(email);
        Challenge current = jdbc.query("""
                SELECT proof, expires_at, attempts FROM registration_challenge
                WHERE email_key = ? FOR UPDATE
                """, result -> result.next() ? new Challenge(result.getBytes(1), result.getLong(2), result.getInt(3))
                : null, key);
        long now = clock.millis();
        if (current == null || current.proof() == null || current.expiresAt() <= now || current.attempts() >= MAX_ATTEMPTS) {
            return R.err(INVALID_CODE);
        }
        if (!MessageDigest.isEqual(current.proof(), proof(email, code))) {
            jdbc.update("UPDATE registration_challenge SET attempts = attempts + 1 WHERE email_key = ?", key);
            return R.err(INVALID_CODE);
        }
        if (registeredEmail(email)) return R.err(INVALID_CODE);

        UserDto form = new UserDto();
        form.setUser(username);
        form.setPwd(password);
        if (users.createUser(form).getCode() != 0) throw new RegistrationConflict();

        Long userId = jdbc.queryForObject("SELECT id FROM `user` WHERE `user` = ?", Long.class, username);
        if (userId == null || jdbc.update("UPDATE `user` SET role_id = ? WHERE id = ? AND role_id = 1",
                AccountAccess.SELF_REGISTERED_ROLE_ID, userId) != 1) throw new RegistrationConflict();
        if (jdbc.update("""
                INSERT INTO registration_account (user_id, email, verified_at) VALUES (?, ?, ?)
                """, userId, email, now) != 1) throw new RegistrationConflict();

        if (jdbc.update("DELETE FROM registration_challenge WHERE email_key = ?", key) != 1) {
            throw new RegistrationConflict();
        }
        return R.ok();
    }

    private boolean registeredEmail(String email) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM registration_account WHERE email = ?", Integer.class, email);
        return count != null && count > 0;
    }

    @Scheduled(fixedDelay = 900_000)
    void removeOldChallenges() {
        if (enabled()) {
            long cutoff = clock.millis() - SEND_WINDOW;
            jdbc.update("DELETE FROM registration_challenge WHERE expires_at < ? AND sent_at < ? LIMIT 1000",
                    cutoff, cutoff);
        }
    }

    @PreDestroy
    void stopDelivery() {
        delivery.shutdownNow();
    }

    private byte[] proof(String email, String code) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(settings.codeKey, "HmacSHA256"));
            hmac.update(email.getBytes(StandardCharsets.US_ASCII));
            hmac.update((byte) 0);
            return hmac.doFinal(code.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Registration proof unavailable", exception);
        }
    }

    private static byte[] emailKey(String email) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(email.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Registration verification unavailable", exception);
        }
    }

    private record Challenge(byte[] proof, long expiresAt, int attempts) {}
    private static final class RegistrationConflict extends RuntimeException {}
}
