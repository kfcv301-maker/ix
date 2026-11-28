package com.admin.controller;

import com.admin.common.lang.R;
import com.admin.common.service.RegistrationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/registration")
public class RegistrationController {
    private final RegistrationService registration;

    public RegistrationController(RegistrationService registration) {
        this.registration = registration;
    }

    @GetMapping("/status")
    public ResponseEntity<R> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(R.ok(Map.of("enabled", registration.enabled())));
    }

    @PostMapping("/code")
    public R requestCode(@Valid @RequestBody CodeRequest request, HttpServletRequest http) {
        return registration.requestCode(request.email(), http);
    }

    @PostMapping("/complete")
    public R complete(@Valid @RequestBody CompleteRequest request, HttpServletRequest http) {
        return registration.complete(request.email(), request.code(), request.username(), request.password(), http);
    }

    public record CodeRequest(
            @NotBlank(message = "请填写邮箱地址") @Size(max = 254, message = "邮箱地址过长") String email) {}

    public record CompleteRequest(
            @NotBlank(message = "请填写邮箱地址") @Size(max = 254, message = "邮箱地址过长") String email,
            @NotBlank(message = "请填写验证码") @Size(max = 6, message = "验证码无效") String code,
            @NotBlank(message = "请填写用户名") @Size(max = 32, message = "用户名过长") String username,
            @NotBlank(message = "请填写密码") @Size(max = 512, message = "密码过长") String password) {}
}
