package com.admin.controller;

import com.admin.common.lang.R;
import com.admin.common.service.TrafficPoolEnrollmentService;
import com.admin.common.utils.JwtUtil;
import com.admin.config.AirportPeerSource;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/api/v1/traffic-pool")
public class TrafficPoolEnrollmentController {
    private final TrafficPoolEnrollmentService enrollment;
    private final AirportPeerSource directSource = new AirportPeerSource("direct", "");
    private final String proxySecret;
    private final String bootstrap;

    public TrafficPoolEnrollmentController(TrafficPoolEnrollmentService enrollment,
            @Value("${traffic-pool.enrollment.proxy-secret:}") String proxySecret) {
        this.enrollment = enrollment;
        this.proxySecret = proxySecret;
        try (var stream = new ClassPathResource("pool-enrollment/bootstrap.sh").getInputStream()) {
            bootstrap = new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException missingAsset) {
            throw new UncheckedIOException("Pool installation script unavailable", missingAsset);
        }
    }

    public record Selection(String id) {}

    @PostMapping("/enrollment/get")
    public ResponseEntity<R> get(@RequestBody Selection selection) {
        return adminResponse(() -> enrollment.settings(user(), selection.id()));
    }

    @PostMapping("/enrollment/save")
    public ResponseEntity<R> save(@RequestBody TrafficPoolEnrollmentService.Settings input) {
        return adminResponse(() -> enrollment.save(user(), input));
    }

    @GetMapping(value = "/bootstrap/script", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> script(HttpServletRequest request) {
        return plain("GET".equals(request.getMethod()) ? HttpStatus.OK : HttpStatus.METHOD_NOT_ALLOWED,
                "GET".equals(request.getMethod()) ? bootstrap : "GET required\n");
    }

    @PostMapping(value = "/bootstrap/claim/{id:[0-9a-f-]{36}}", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> claim(@PathVariable("id") String id, HttpServletRequest request) {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        String token = authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : null;
        try {
            return plain(HttpStatus.OK, enrollment.claim(id, token, request.getHeader("X-Pool-Host-Key"),
                    peer(request)));
        } catch (SecurityException denied) {
            return plain(HttpStatus.FORBIDDEN, "安装授权无效\n");
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            return plain(HttpStatus.CONFLICT, rejected.getMessage() + "\n");
        } catch (DataIntegrityViolationException unavailable) {
            return plain(HttpStatus.CONFLICT, "该服务器已被面板占用，或安装正在进行\n");
        }
    }

    private String peer(HttpServletRequest request) {
        if (proxySecret.isEmpty()) return directSource.resolveEnrollmentRequest(request);
        String authorization = request.getHeader("X-Lunaris-Pool-Proxy");
        if (!proxySecret.matches("[a-f0-9]{64}") || authorization == null || !authorization.matches("[a-f0-9]{64}")
                || !MessageDigest.isEqual(proxySecret.getBytes(StandardCharsets.US_ASCII),
                authorization.getBytes(StandardCharsets.US_ASCII))) return null;
        return request.getHeader("X-Lunaris-Pool-Peer");
    }

    private Long user() {
        return Long.valueOf(JwtUtil.getUserIdFromToken());
    }

    private ResponseEntity<R> adminResponse(java.util.function.Supplier<?> action) {
        R result;
        try {
            result = R.ok(action.get());
        } catch (SecurityException denied) {
            result = R.err(403, "仅管理员可以查看或修改流量池安装命令");
        } catch (IllegalStateException | IllegalArgumentException invalid) {
            result = R.err(invalid.getMessage());
        }
        return ResponseEntity.ok().headers(privateHeaders()).body(result);
    }

    private static ResponseEntity<String> plain(HttpStatus status, String script) {
        return ResponseEntity.status(status).headers(privateHeaders())
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8)).body(script);
    }

    private static HttpHeaders privateHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store, private, max-age=0");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        return headers;
    }
}
