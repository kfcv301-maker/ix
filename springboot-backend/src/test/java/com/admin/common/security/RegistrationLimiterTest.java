package com.admin.common.security;

import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

class RegistrationLimiterTest {
    @Test
    void forwardingHeaderAndWrapperCannotChangeRateLimitIdentity() {
        MockHttpServletRequest transport = new MockHttpServletRequest();
        transport.setRemoteAddr("192.0.2.1");
        transport.addHeader("X-Forwarded-For", "192.0.2.99");
        HttpServletRequestWrapper wrapper = new HttpServletRequestWrapper(transport) {
            @Override public String getRemoteAddr() { return "192.0.2.99"; }
        };

        assertEquals("192.0.2.1", RegistrationLimiter.transportPeer(wrapper));
        RegistrationLimiter limits = new RegistrationLimiter();
        assertTrue(limits.allowSend("one@example.test", transport));
        assertTrue(limits.allowSend("one@example.test", wrapper));
        assertFalse(limits.allowSend("one@example.test", transport));
    }
}
