package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.common.shop.EpayGateway;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EpaySettingsController {
    public static final String SETTINGS_PATH = "/api/v1/shop/admin/payment";
    public static final String SAVE_PATH = SETTINGS_PATH + "/save";

    private final EpayGateway gateway;

    public EpaySettingsController(EpayGateway gateway) {
        this.gateway = gateway;
    }

    @RequireRole
    @PostMapping(SETTINGS_PATH)
    public R status(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return R.ok(gateway.status());
    }

    @RequireRole
    @PostMapping(SAVE_PATH)
    public R save(@RequestBody EpayGateway.Setup body, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            return R.ok(gateway.save(body));
        } catch (IllegalArgumentException invalid) {
            return R.err(invalid.getMessage());
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public R invalidRequest(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return R.err("支付设置请求格式有误");
    }
}
