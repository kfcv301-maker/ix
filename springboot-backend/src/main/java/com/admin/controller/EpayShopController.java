package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.common.shop.EpayGateway;
import com.admin.common.shop.TunnelShop;
import com.admin.common.utils.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@RestController
public class EpayShopController {
    private final TunnelShop shop;

    public EpayShopController(TunnelShop shop) {
        this.shop = shop;
    }

    @PostMapping("/api/v1/shop/catalog")
    public R catalog() {
        return R.ok(shop.catalog());
    }

    @PostMapping("/api/v1/shop/orders/create")
    public R createOrder(@Valid @RequestBody CreateOrder body) {
        try {
            return R.ok(shop.createOrder(JwtUtil.getUserIdFromToken(), body.productId(), body.expectedAmountFen()));
        } catch (IllegalArgumentException invalid) {
            return R.err(invalid.getMessage());
        }
    }

    @PostMapping("/api/v1/shop/orders")
    public R orders() {
        return R.ok(shop.orders(JwtUtil.getUserIdFromToken()));
    }

    @RequireRole
    @PostMapping("/api/v1/shop/admin/products")
    public R adminProducts() {
        return R.ok(shop.adminCatalog());
    }

    @RequireRole
    @PostMapping("/api/v1/shop/admin/products/save")
    public R saveProduct(@Valid @RequestBody TunnelShop.ProductInput body) {
        try {
            return R.ok(shop.save(body));
        } catch (IllegalArgumentException invalid) {
            return R.err(invalid.getMessage());
        }
    }

    @RequireRole
    @PostMapping("/api/v1/shop/admin/orders")
    public R adminOrders() {
        return R.ok(shop.allOrders());
    }

    @GetMapping(value = EpayGateway.NOTIFY_PATH, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> notifyGet(HttpServletRequest request) {
        return notifyPayment(request);
    }

    @PostMapping(value = EpayGateway.NOTIFY_PATH,
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> notifyPost(HttpServletRequest request) {
        return notifyPayment(request);
    }

    private ResponseEntity<String> notifyPayment(HttpServletRequest request) {
        if (request.getContentLengthLong() > 8192 || length(request.getQueryString()) > 8192) {
            return ResponseEntity.badRequest().body("fail");
        }
        Map<String, String> fields = flatten(request.getParameterMap());
        try {
            if (fields == null || !shop.applyVerifiedNotification(fields)) {
                return ResponseEntity.badRequest().body("fail");
            }
            return ResponseEntity.ok("success");
        } catch (DataAccessException transientFailure) {
            log.warn("易支付回调等待数据库处理重试");
            return ResponseEntity.status(503).body("fail");
        }
    }

    static Map<String, String> flatten(Map<String, String[]> parameters) {
        if (parameters.size() > 32) return null;
        int totalBytes = 0;
        var flattened = new HashMap<String, String>();
        for (var entry : parameters.entrySet()) {
            String key = entry.getKey();
            String[] values = entry.getValue();
            if (!key.matches("[A-Za-z_][A-Za-z0-9_]{0,47}") || values == null || values.length != 1) return null;
            String value = values[0];
            if (value == null || value.length() > 1500 || value.indexOf('&') >= 0
                    || value.codePoints().anyMatch(Character::isISOControl)) return null;
            totalBytes += key.length() + value.getBytes(StandardCharsets.UTF_8).length;
            if (totalBytes > 8192) return null;
            flattened.put(key, value);
        }
        return flattened;
    }

    private static int length(String value) {
        return value == null ? 0 : value.length();
    }

    public record CreateOrder(@NotBlank @Pattern(regexp="[0-9a-f]{32}") String productId,
                              @Min(1) @Max(100_000_000) Integer expectedAmountFen) {}
}
