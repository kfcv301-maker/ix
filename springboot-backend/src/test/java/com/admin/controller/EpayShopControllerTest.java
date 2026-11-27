package com.admin.controller;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class EpayShopControllerTest {
    @Test
    void callbackRejectsAmbiguousFormValuesAndRetainsFutureFields() {
        assertNull(EpayShopController.flatten(Map.of("money", new String[]{"1.00", "25.00"})));
        assertNull(EpayShopController.flatten(Map.of("name", new String[]{"test&money=1.00"})));
        assertNull(EpayShopController.flatten(Map.of("name", new String[]{"test\n"})));
        assertNull(EpayShopController.flatten(Map.of("name&pid", new String[]{"value"})));
        var accepted = EpayShopController.flatten(Map.of("money", new String[]{"25.00"},
                "future_field", new String[]{"compatible"}, "sign", new String[]{"dGVzdA=="}));
        assertNotNull(accepted);
        assertEquals("compatible", accepted.get("future_field"));
        assertEquals("dGVzdA==", accepted.get("sign"));
    }
}
