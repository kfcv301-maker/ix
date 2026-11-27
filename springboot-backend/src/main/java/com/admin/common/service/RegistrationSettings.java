package com.admin.common.service;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class RegistrationSettings {
    private static final Pattern ADDRESS = Pattern.compile(
            "[A-Za-z0-9.!#$%&'*+/=?^_{|}~`-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+");
    private static final Pattern MAIL_HOST = Pattern.compile("[A-Za-z0-9.-]{1,253}");

    final boolean enabled;
    final byte[] codeKey;
    final String host;
    final int port;
    final String security;
    final String username;
    final String password;
    final String from;

    RegistrationSettings(@Value("${PANEL_REGISTRATION_ENABLED:false}") String enabled,
                         @Value("${PANEL_REGISTRATION_CODE_KEY:}") String codeKey,
                         @Value("${PANEL_SMTP_HOST:}") String host,
                         @Value("${PANEL_SMTP_PORT:587}") String port,
                         @Value("${PANEL_SMTP_SECURITY:starttls}") String security,
                         @Value("${PANEL_SMTP_USERNAME:}") String username,
                         @Value("${PANEL_SMTP_PASSWORD:}") String password,
                         @Value("${PANEL_SMTP_FROM:}") String from) {
        this.enabled = "true".equalsIgnoreCase(enabled.trim());
        this.codeKey = codeKey.getBytes(StandardCharsets.UTF_8);
        this.host = host.trim();
        this.port = parsePort(port);
        this.security = security.trim().toLowerCase(Locale.ROOT);
        this.username = username;
        this.password = password;
        this.from = from.trim();
    }

    private static int parsePort(String port) {
        try {
            return Integer.parseInt(port.trim());
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    boolean configured() {
        return enabled && codeKey.length >= 32 && MAIL_HOST.matcher(host).matches()
                && port >= 1 && port <= 65535 && ("starttls".equals(security) || "tls".equals(security))
                && !username.isBlank() && !password.isBlank() && normalizeEmail(from) != null;
    }

    static String normalizeEmail(String email) {
        if (email == null || email.length() > 254) return null;
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (!ADDRESS.matcher(normalized).matches()) return null;
        String localPart = normalized.substring(0, normalized.indexOf('@'));
        if (localPart.startsWith(".") || localPart.endsWith(".") || localPart.contains("..")) return null;
        return normalized;
    }
}
