package com.admin.common.service;

import com.admin.common.constants.AccountAccess;
import com.admin.common.dto.UserDto;
import com.admin.common.lang.R;
import com.admin.common.security.RegistrationLimiter;
import com.admin.common.utils.PasswordHashes;
import com.admin.service.UserService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mail.MailSendException;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RegistrationServiceTest {
    private static final String EMAIL = "customer@example.test";
    private static final String PASSWORD = "a private test password";
    private final MutableClock clock = new MutableClock();
    private final RegistrationSchema schema = mock(RegistrationSchema.class);
    private final RegistrationMailSender mail = mock(RegistrationMailSender.class);
    private final UserService users = mock(UserService.class);
    private JdbcTemplate jdbc;
    private RegistrationService registration;

    @BeforeEach
    void setup() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE `user` (
                    id INT AUTO_INCREMENT PRIMARY KEY, `user` VARCHAR(100) UNIQUE NOT NULL,
                    pwd VARCHAR(100) NOT NULL, role_id INT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE registration_account (
                    user_id INT PRIMARY KEY REFERENCES `user`(id) ON DELETE CASCADE,
                    email VARCHAR(254) UNIQUE NOT NULL, verified_at BIGINT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE registration_challenge (
                    email_key BINARY(32) PRIMARY KEY, proof BINARY(32),
                    expires_at BIGINT NOT NULL, sent_at BIGINT NOT NULL,
                    send_window_at BIGINT NOT NULL, send_count INT NOT NULL, attempts INT NOT NULL
                )
                """);
        when(schema.ready()).thenReturn(true);
        when(users.createUser(any())).thenAnswer(invocation -> {
            UserDto input = invocation.getArgument(0);
            assertNull(input.getStatus());
            jdbc.update("INSERT INTO `user` (`user`, pwd, role_id) VALUES (?, ?, 1)", input.getUser(),
                    PasswordHashes.encode(input.getPwd()));
            return R.ok();
        });
        var settings = new RegistrationSettings("true", "unittest-code-key-aaaaaaaa-bbbbbbbb-cccccccc",
                "smtp.example.test", "587", "starttls", "username", "password", "sender@example.test");
        registration = new RegistrationService(jdbc, new DataSourceTransactionManager(dataSource), settings,
                schema, mail, new RegistrationLimiter(), users, clock);
    }

    @AfterEach
    void cleanup() {
        registration.stopDelivery();
        jdbc.execute("DROP ALL OBJECTS");
    }

    @Test
    void correctProofCommitsCustomerAndPrivateEmailOwnershipOnce() {
        String code = sendCode();
        byte[] proof = jdbc.queryForObject("SELECT proof FROM registration_challenge", byte[].class);
        assertTrue(proof.length == 32 && !Arrays.equals(proof, code.getBytes(StandardCharsets.US_ASCII)));

        assertEquals(0, complete("Customer@Example.test", code, "new-customer").getCode());
        assertNotEquals(0, complete(EMAIL, code, "replayed").getCode());
        assertEquals(AccountAccess.SELF_REGISTERED_ROLE_ID,
                jdbc.queryForObject("SELECT role_id FROM `user`", Integer.class));
        assertEquals(EMAIL, jdbc.queryForObject("SELECT email FROM registration_account", String.class));
        assertTrue(PasswordHashes.matches(PASSWORD, jdbc.queryForObject("SELECT pwd FROM `user`", String.class)));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM registration_challenge", Integer.class));
        registration.deliver(EMAIL);
        verify(mail, times(1)).sendCode(eq(EMAIL), anyString());

        jdbc.update("DELETE FROM `user` WHERE `user` = 'new-customer'");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM registration_account", Integer.class));
    }

    @Test
    void guessesCommitAttemptCountsAndCannotBeReplayedAfterLimit() {
        String code = sendCode();
        String wrong = "000000".equals(code) ? "999999" : "000000";
        String lastMessage = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            R result = complete(EMAIL, wrong, "new-customer");
            assertNotEquals(0, result.getCode());
            lastMessage = result.getMsg();
        }
        assertEquals(5, jdbc.queryForObject("SELECT attempts FROM registration_challenge", Integer.class));
        R locked = complete(EMAIL, code, "new-customer");
        assertEquals(lastMessage, locked.getMsg());
        verifyNoInteractions(users);
    }

    @Test
    void cooldownHourlySendCapAndExpiryApplyPerEmail() {
        String code = sendCode();
        registration.deliver(EMAIL);
        verify(mail, times(1)).sendCode(eq(EMAIL), anyString());
        clock.advance(TimeUnit.MINUTES.toMillis(11));
        assertNotEquals(0, complete(EMAIL, code, "new-customer").getCode());
        registration.deliver(EMAIL);
        clock.advance(TimeUnit.MINUTES.toMillis(2));
        registration.deliver(EMAIL);
        clock.advance(TimeUnit.MINUTES.toMillis(2));
        registration.deliver(EMAIL);
        verify(mail, times(3)).sendCode(eq(EMAIL), anyString());
        clock.advance(TimeUnit.HOURS.toMillis(1));
        registration.deliver(EMAIL);
        verify(mail, times(4)).sendCode(eq(EMAIL), anyString());
    }

    @Test
    void failedResendKeepsPreviousCodeAndCountsAgainstSendQuota() {
        String code = sendCode();
        doThrow(new MailSendException("fixture failure")).when(mail).sendCode(eq(EMAIL), anyString());
        clock.advance(TimeUnit.MINUTES.toMillis(2));
        registration.deliver(EMAIL);

        assertEquals(2, jdbc.queryForObject("SELECT send_count FROM registration_challenge", Integer.class));
        assertEquals(0, complete(EMAIL, code, "new-customer").getCode());
    }

    @Test
    void overlappingCompletionCreatesOnlyOneCustomer() throws Exception {
        String code = sendCode();
        CountDownLatch together = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Callable<R> first = () -> {
                together.await();
                return complete(EMAIL, code, "customer-first");
            };
            Callable<R> second = () -> {
                together.await();
                return complete(EMAIL, code, "customer-second");
            };
            Future<R> one = workers.submit(first);
            Future<R> two = workers.submit(second);
            together.countDown();
            assertEquals(1, (one.get(8, TimeUnit.SECONDS).getCode() == 0 ? 1 : 0)
                    + (two.get(8, TimeUnit.SECONDS).getCode() == 0 ? 1 : 0));
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM `user`", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM registration_account", Integer.class));
        verify(users, times(1)).createUser(any());
    }

    @Test
    void uniqueUserConflictRollsBackWithoutUnverifiedCustomerOrRevivingLegacyUser() {
        jdbc.update("INSERT INTO `user` (`user`, pwd, role_id) VALUES ('taken-user', 'legacy-hash', 1)");
        String code = sendCode();
        assertNotEquals(0, complete(EMAIL, code, "taken-user").getCode());
        assertEquals(1, jdbc.queryForObject("SELECT role_id FROM `user`", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM registration_account", Integer.class));
        assertEquals(0, complete(EMAIL, code, "available-user").getCode());
    }

    @Test
    void disabledRegistrationHasNoSideEffectsAndEmailParsingRejectsMultipleRecipients() {
        when(schema.ready()).thenReturn(false);
        assertNotEquals(0, registration.requestCode(EMAIL, request()).getCode());
        assertNotEquals(0, complete(EMAIL, "123456", "new-customer").getCode());
        verifyNoInteractions(mail, users);

        assertEquals(EMAIL, RegistrationSettings.normalizeEmail("Customer@EXAMPLE.test"));
        assertNull(RegistrationSettings.normalizeEmail("customer..bad@example.test"));
        assertNull(RegistrationSettings.normalizeEmail("a@example.test,other@example.test"));
        assertNull(RegistrationSettings.normalizeEmail("a@example.test\r\nCc:b@example.test"));
    }

    private String sendCode() {
        registration.deliver(EMAIL);
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(mail).sendCode(eq(EMAIL), code.capture());
        assertTrue(code.getValue().matches("[0-9]{6}"));
        return code.getValue();
    }

    private R complete(String email, String code, String username) {
        return registration.complete(email, code, username, PASSWORD, request());
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.101");
        return request;
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong time = new AtomicLong(1_800_000_000_000L);

        @Override public long millis() { return time.get(); }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }

        void advance(long millis) {
            time.addAndGet(millis);
        }
    }
}
