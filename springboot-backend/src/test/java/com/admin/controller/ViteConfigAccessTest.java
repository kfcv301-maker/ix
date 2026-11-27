package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.service.ViteConfigService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.*;

class ViteConfigAccessTest {
    private final ViteConfigController controller = new ViteConfigController();

    @Test
    void publicReadOnlyReachesKnownBrowserSettings() {
        controller.viteConfigService = mock(ViteConfigService.class);
        assertEquals(404, controller.getConfigByName(Map.of("name", "server_only_setting")).getCode());
        assertEquals(404, controller.getConfigByName(Map.of()).getCode());
        verifyNoInteractions(controller.viteConfigService);

        when(controller.viteConfigService.getConfigByName("app_name")).thenReturn(R.ok("Lunaris Relay"));
        assertEquals(0, controller.getConfigByName(Map.of("name", "app_name")).getCode());
    }

    @Test
    void settingUpdatesAreScopedAndListingRequiresAdmin() throws Exception {
        controller.viteConfigService = mock(ViteConfigService.class);
        assertNotNull(ViteConfigController.class.getMethod("getConfigs").getAnnotation(RequireRole.class));
        assertEquals(-1, controller.updateConfigs(Map.of("server_only_setting", "placeholder")).getCode());
        assertEquals(-1, controller.updateConfig(Map.of("name", "captcha_type")).getCode());
        verifyNoInteractions(controller.viteConfigService);
    }
}
