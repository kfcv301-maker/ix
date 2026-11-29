package com.admin.controller;

import com.admin.common.aop.RoleAspect;
import com.admin.common.shop.EpayGateway;
import com.admin.common.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class EpaySettingsControllerTest {
    @Test
    void buyerCannotReadOrWriteSettings() {
        EpayGateway gateway = mock(EpayGateway.class);
        AspectJProxyFactory factory = new AspectJProxyFactory(new EpaySettingsController(gateway));
        factory.addAspect(new RoleAspect());
        EpaySettingsController controller = factory.getProxy();
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "buyer-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(() -> JwtUtil.getRoleIdFromToken("buyer-token")).thenReturn(2);
            assertEquals(403, controller.status(new MockHttpServletResponse()).getCode());
            assertEquals(403, controller.save(null, new MockHttpServletResponse()).getCode());
            verifyNoInteractions(gateway);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void malformedSetupReturnsGenericErrorWithoutEchoingTheBody() throws Exception {
        var gateway = mock(EpayGateway.class);
        var mvc = MockMvcBuilders.standaloneSetup(new EpaySettingsController(gateway)).build();
        mvc.perform(post(EpaySettingsController.SAVE_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantPrivateKey\":\"local-fixture-value\",\"enabled\":{\"invalid\":true}}"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.msg").value("支付设置请求格式有误"))
                .andExpect(jsonPath("$.code").value(-1));
        verifyNoInteractions(gateway);
    }
}
