package com.admin.common.security;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import org.springframework.stereotype.Component;

@Component
public class RegistrationLimiter {
    private final LoginAttemptLimiter send = new LoginAttemptLimiter(Clock.systemUTC(), 2, 24, 2048);
    private final LoginAttemptLimiter register = new LoginAttemptLimiter(Clock.systemUTC(), 8, 48, 4096);
    private final LoginAttemptLimiter allSends = new LoginAttemptLimiter(Clock.systemUTC(), 30, 30, 4);
    private final LoginAttemptLimiter allRegistrations = new LoginAttemptLimiter(Clock.systemUTC(), 80, 80, 4);

    public boolean allowSend(String email, HttpServletRequest request) {
        return send.tryAcquire(email, transportPeer(request)) && allSends.tryAcquire("all", "all");
    }

    public boolean allowRegistration(String email, HttpServletRequest request) {
        return register.tryAcquire(email, transportPeer(request)) && allRegistrations.tryAcquire("all", "all");
    }

    // Ignore untrusted forwarding headers, including address rewrites by servlet wrappers.
    static String transportPeer(HttpServletRequest request) {
        ServletRequest peer = request;
        for (int i = 0; i < 32 && peer instanceof ServletRequestWrapper wrapper; i++) {
            peer = wrapper.getRequest();
        }
        return peer == null || peer instanceof ServletRequestWrapper ? "unknown" : peer.getRemoteAddr();
    }
}
