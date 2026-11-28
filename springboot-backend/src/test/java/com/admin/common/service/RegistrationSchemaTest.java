package com.admin.common.service;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RegistrationSchemaTest {
    @Test
    void absentOrInvalidSettingsDoNotPreventTheSpringContextFromStarting() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var runner = new ApplicationContextRunner()
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withUserConfiguration(RegistrationSettings.class, RegistrationSchema.class, RegistrationMailSender.class);
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertFalse(context.getBean(RegistrationSchema.class).ready());
        });
        runner.withPropertyValues(
                "PANEL_REGISTRATION_ENABLED=invalid",
                "PANEL_SMTP_PORT=not-a-port"
        ).run(context -> {
            assertNull(context.getStartupFailure());
            assertFalse(context.getBean(RegistrationSchema.class).ready());
        });
        runner.withPropertyValues(
                "PANEL_REGISTRATION_ENABLED=true",
                "PANEL_REGISTRATION_CODE_KEY=example-key-with-at-least-thirty-two-bytes",
                "PANEL_SMTP_HOST=smtp.example.test",
                "PANEL_SMTP_PORT=invalid",
                "PANEL_SMTP_FROM=sender@example.test",
                "PANEL_SMTP_USERNAME=demo",
                "PANEL_SMTP_PASSWORD=demo-only"
        ).run(context -> {
            assertNull(context.getStartupFailure());
            assertFalse(context.getBean(RegistrationSchema.class).ready());
        });
        verify(jdbc, never()).execute(anyString());
        verify(jdbc, never()).queryForList(anyString(), eq(String.class));
    }

    @Test
    void historicalDuplicateUsernamesDisableRegistrationWithoutInterruptingStartup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of());
        doThrow(new DataIntegrityViolationException("fixture conflicting legacy rows")).when(jdbc)
                .execute(startsWith("CREATE UNIQUE INDEX"));
        var settings = new RegistrationSettings("true", "example-key-with-at-least-thirty-two-bytes",
                "smtp.example.test", "587", "starttls", "demo", "demo-only", "sender@example.test");
        var schema = new RegistrationSchema(jdbc, settings);
        assertDoesNotThrow(schema::migrate);
        assertFalse(schema.ready());
    }
}
