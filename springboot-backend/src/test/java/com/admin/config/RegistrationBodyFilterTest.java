package com.admin.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class RegistrationBodyFilterTest {
    @Test
    void rejectsOversizedRegistrationPostsWithOrWithoutDeclaredLength() throws Exception {
        for (String path : new String[]{"/api/v1/registration/code", "/api/v1/registration/complete;v=1"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", path) {
                @Override public long getContentLengthLong() { return -1; }
            };
            request.setContent(new byte[8193]);
            MockHttpServletResponse response = new MockHttpServletResponse();
            new RegistrationBodyFilter().doFilter(request, response,
                    (in, out) -> fail("An oversized registration body reached JSON deserialization"));
            assertEquals(413, response.getStatus());
        }
    }
}
