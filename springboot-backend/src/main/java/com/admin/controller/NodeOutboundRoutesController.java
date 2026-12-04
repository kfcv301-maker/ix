package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.constants.ForwardStatus;
import com.admin.common.dto.GostDto;
import com.admin.common.lang.R;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/node")
public class NodeOutboundRoutesController extends BaseController {
    private static final int PAGE_SIZE = 12;
    private static final Pattern SERVICE_NAME = Pattern.compile("([1-9][0-9]{0,18})_[0-9]{1,19}_[0-9]{1,19}_(tcp|udp|tls)");
    private static final Pattern BYTE_COUNT = Pattern.compile("[0-9]{1,20}");
    private static final Set<String> STRATEGIES = Set.of("fifo", "rand", "round", "hash");
    private static final Set<String> PROBE_STATES = Set.of("checking", "stale", "degraded", "healthy", "recovering", "unhealthy");
    private static final long MAX_TIMESTAMP = 253402300799999L;

    public record Request(@NotNull @Min(1) Long nodeId, @Min(0) int offset) {}

    @RequireRole
    @PostMapping("/outbound-routes")
    public R outboundRoutes(@Valid @RequestBody Request request) {
        Long nodeId = request.nodeId();
        if (nodeService.getById(nodeId) == null) {
            return R.err("节点不存在");
        }
        String connection = WebSocketServer.nodeConnectionIdentity(nodeId);
        if (connection == null) {
            return R.err("节点离线，暂时无法读取出站数据");
        }

        GostDto report = WebSocketServer.send_msg(nodeId, Map.of("offset", request.offset()), "GetOutboundRoutes");
        if (!connection.equals(WebSocketServer.nodeConnectionIdentity(nodeId))) {
            return R.err("节点连接已变化，请刷新");
        }
        if ("UnknownCommandResponse".equals(report.getResponseType())) {
            return R.err("当前节点版本未提供出站统计，升级节点程序后可查看");
        }
        if (!"GetOutboundRoutesResponse".equals(report.getResponseType()) ||
                !(report.getData() instanceof JSONObject payload) || !"OK".equals(report.getMsg())) {
            return R.err("未收到出站统计，请稍后刷新");
        }

        List<Map<String, Object>> routes = new ArrayList<>();
        Integer next;
        try {
            JSONArray rawRoutes = payload.getJSONArray("routes");
            if (payload.getIntValue("version") != 1 || rawRoutes == null || rawRoutes.size() > PAGE_SIZE) {
                return R.err("节点返回的出站数据格式无效");
            }
            next = payload.getInteger("nextOffset");
            if (next != null && (rawRoutes.size() != PAGE_SIZE || next.longValue() != (long) request.offset() + PAGE_SIZE)) {
                return R.err("节点返回的出站分页格式无效");
            }
            for (Object value : rawRoutes) {
                if (!(value instanceof JSONObject raw)) {
                    return R.err("节点返回的出站数据格式无效");
                }
                routes.add(parseRoute(raw));
            }
        } catch (IllegalArgumentException | JSONException ex) {
            return R.err("节点返回的出站数据格式无效");
        }

        List<Long> ids = routes.stream().map(route -> (Long) route.get("forwardId")).distinct().toList();
        Map<Long, Forward> forwards = ids.isEmpty() ? Map.of() : forwardService.listByIds(ids).stream()
                .collect(Collectors.toMap(Forward::getId, Function.identity()));
        for (Map<String, Object> route : routes) {
            Forward forward = forwards.get(route.get("forwardId"));
            if (forward != null) {
                Integer status = forward.getStatus();
                route.put("forwardName", forward.getName());
                boolean paused = Objects.equals(status, ForwardStatus.PAUSED);
                route.put("paused", paused);
                route.put("editable", !paused && !Objects.equals(status, ForwardStatus.SYNCING)
                        && !Objects.equals(status, ForwardStatus.DELETING));
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("routes", routes);
        if (next != null) {
            response.put("nextOffset", next);
        }
        return R.ok(response);
    }

    private Map<String, Object> parseRoute(JSONObject raw) {
        String service = raw.getString("service");
        var match = SERVICE_NAME.matcher(service == null ? "" : service);
        String protocol = raw.getString("protocol");
        String strategy = raw.getString("strategy");
        String address = raw.getString("address");
        String upload = raw.getString("uploadBytes");
        String download = raw.getString("downloadBytes");
        int position = raw.getIntValue("position");
        long active = raw.getLongValue("active");
        long lastDial = raw.getLongValue("lastDial");
        if (!match.matches() || !("tcp".equals(protocol) || "udp".equals(protocol)) ||
                !(match.group(2).equals(protocol) || match.group(2).equals("tls")) ||
                strategy == null || !STRATEGIES.contains(strategy) || address == null || address.isBlank() ||
                address.length() > 262 || upload == null || !BYTE_COUNT.matcher(upload).matches() ||
                download == null || !BYTE_COUNT.matcher(download).matches() || position < 1 || active < 0 ||
                lastDial < -MAX_TIMESTAMP || lastDial > MAX_TIMESTAMP) {
            throw new IllegalArgumentException("invalid outbound route");
        }
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("forwardId", Long.parseLong(match.group(1)));
        route.put("service", service);
        route.put("strategy", strategy);
        route.put("protocol", protocol);
        route.put("address", address);
        route.put("position", position);
        route.put("uploadBytes", upload);
        route.put("downloadBytes", download);
        route.put("active", active);
        route.put("lastDial", lastDial);
        if (raw.containsKey("health")) {
            if (!"tcp".equals(protocol) || !(raw.get("health") instanceof JSONObject health)) {
                throw new IllegalArgumentException("invalid outbound health");
            }
            route.put("health", parseHealth(health));
        }
        return route;
    }

    private Map<String, Object> parseHealth(JSONObject health) {
        if (!(health.get("state") instanceof String state) || !PROBE_STATES.contains(state) ||
                !(health.get("eligible") instanceof Boolean eligible) ||
                eligible != (state.equals("healthy") || state.equals("degraded"))) {
            throw new IllegalArgumentException("invalid outbound probe state");
        }
        long failureThreshold = healthNumber(health, "failureThreshold", 1, 100);
        long recoveryThreshold = healthNumber(health, "recoveryThreshold", 1, 100);
        long failures = healthNumber(health, "failures", 0, failureThreshold);
        long successes = healthNumber(health, "successes", 0, recoveryThreshold);
        long checkedAt = healthNumber(health, "checkedAt", 0, MAX_TIMESTAMP);
        if ((failures > 0 && successes > 0) || (checkedAt == 0 && (!state.equals("checking") || failures > 0 || successes > 0))) {
            throw new IllegalArgumentException("invalid outbound probe counters");
        }
        return Map.of("state", state, "eligible", eligible, "checkedAt", checkedAt,
                "failures", failures, "successes", successes,
                "failureThreshold", failureThreshold, "recoveryThreshold", recoveryThreshold,
                "intervalSeconds", healthNumber(health, "intervalSeconds", 1, 3600),
                "timeoutSeconds", healthNumber(health, "timeoutSeconds", 1, 60));
    }

    private long healthNumber(JSONObject health, String key, long min, long max) {
        Object value = health.get(key);
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalArgumentException("invalid outbound probe field: " + key);
        }
        long number = ((Number) value).longValue();
        if (number < min || number > max) {
            throw new IllegalArgumentException("invalid outbound probe field: " + key);
        }
        return number;
    }
}
