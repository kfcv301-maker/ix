package com.admin.common.utils;


import com.admin.common.dto.GostConfigDto;
import com.admin.common.dto.GostDto;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.entity.Node;
import com.admin.service.NodeService;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import jakarta.annotation.Resource;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;


@Slf4j
public class WebSocketServer extends TextWebSocketHandler {

    @Resource
    NodeService nodeService;

    // 存储所有活跃的 WebSocket 连接（
    private static final CopyOnWriteArraySet<WebSocketSession> activeSessions = new CopyOnWriteArraySet<>();
    
    // 存储节点ID和对应的WebSocket session映射
    private static final ConcurrentHashMap<Long, WebSocketSession> nodeSessions = new ConcurrentHashMap<>();
    private static final Set<Long> managedPoolNodes = ConcurrentHashMap.newKeySet();
    private static final Object[] nodeLifecycleLocks = new Object[64];
    static {
        for (int index = 0; index < nodeLifecycleLocks.length; index++) nodeLifecycleLocks[index] = new Object();
    }

    private static Object nodeLifecycleLock(Long nodeId) {
        return nodeLifecycleLocks[Math.floorMod(nodeId.hashCode(), nodeLifecycleLocks.length)];
    }

    // One bounded snapshot per connected node. Never persist metrics or ask an
    // Agent for another expensive sample just because a browser opens a page.
    private static final ConcurrentHashMap<Long, NodeMetricSnapshot> latestNodeMetrics = new ConcurrentHashMap<>();
    private static final AtomicLong metricSequence = new AtomicLong();
    private static final long MAX_SNAPSHOT_AGE_MS = 30_000;

    private record NodeMetricSnapshot(String sessionId, JSONObject summary, JSONObject detail,
                                      long receivedAt, long sequence) { }

    private static final String observationEpoch = java.util.UUID.randomUUID().toString();

    /** Passive counters only, for administrator pool estimates; never asks an Agent for work. */
    public static com.admin.common.service.TrafficPoolState.TrafficSample trafficPoolSample(Long nodeId,long now) {
        var sample=continuitySample(nodeId,now);
        var snapshot=latestNodeMetrics.get(nodeId);
        if(sample==null || snapshot==null || !sample.session().equals(snapshot.sessionId()))return null;
        var rx=snapshot.summary().getLong("bytes_received");var tx=snapshot.summary().getLong("bytes_transmitted");
        if(rx==null || tx==null || rx<0 || tx<0)return null;
        return new com.admin.common.service.TrafficPoolState.TrafficSample(snapshot.receivedAt(),sample.uptime(),rx,tx);
    }

    public record PoolMonitor(long reportedAt, long uptime, Double cpuPercent, Double memoryPercent,
                              Long rxBytes, Long txBytes, Long tcpConnections, Long udpConnections) { }

    public static PoolMonitor poolMonitor(Long nodeId,long now) {
        var sample=continuitySample(nodeId,now);
        var snapshot=latestNodeMetrics.get(nodeId);
        if(sample==null || snapshot==null || !sample.session().equals(snapshot.sessionId())) return null;
        var summary=snapshot.summary();
        var detail=snapshot.detail();
        return new PoolMonitor(snapshot.receivedAt(),summary.getLongValue("uptime"),
                summary.getDouble("cpu_usage"),summary.getDouble("memory_usage"),
                summary.getLong("bytes_received"),summary.getLong("bytes_transmitted"),
                detail.getLong("tcp_connections"),detail.getLong("udp_connections"));
    }

    /** Server-observed IP only; never exposes it in browser metrics or asks the Agent for work. */
    public static com.admin.common.service.AirportSyncState.Sample airportSample(Long nodeId,long now) {
        WebSocketSession session=nodeSessions.get(nodeId);
        NodeMetricSnapshot snapshot=latestNodeMetrics.get(nodeId);
        if (session==null || snapshot==null || !session.isOpen() || !session.getId().equals(snapshot.sessionId())
                || Boolean.TRUE.equals(session.getAttributes().get("monitorRetired"))
                || now<snapshot.receivedAt() || now-snapshot.receivedAt()>MAX_SNAPSHOT_AGE_MS) return null;
        Object ip=session.getAttributes().get(com.admin.config.AirportPeerSource.ATTRIBUTE);
        Object secret=session.getAttributes().get("nodeSecret");
        if (!(ip instanceof String) || !(secret instanceof String) || nodeSessions.get(nodeId)!=session) return null;
        return new com.admin.common.service.AirportSyncState.Sample((String)ip,snapshot.receivedAt(),
                observationEpoch+":"+session.getId(),com.admin.common.service.AirportSyncState.digest((String)secret));
    }

    /** Read existing reports only. Never sends commands or changes Agent connection state. */
    public static com.admin.common.service.NodeContinuityObservation.Sample continuitySample(Long nodeId, long now) {
        NodeMetricSnapshot snapshot=latestNodeMetrics.get(nodeId);
        WebSocketSession session=nodeSessions.get(nodeId);
        if (snapshot==null || session==null || !session.isOpen() || !snapshot.sessionId().equals(session.getId())
                || Boolean.TRUE.equals(session.getAttributes().get("monitorRetired"))
                || now<snapshot.receivedAt() || now-snapshot.receivedAt()>MAX_SNAPSHOT_AGE_MS) return null;
        try {
            var sample=new com.admin.common.service.NodeContinuityObservation.Sample(observationEpoch,snapshot.sessionId(),
                    snapshot.receivedAt(),snapshot.summary().getLongValue("uptime"),
                    snapshot.detail().getIntValue("cpu_cores"),snapshot.detail().getLongValue("memory_total"),
                    snapshot.detail().getLongValue("disk_total"));
            return nodeSessions.get(nodeId)==session ? sample : null;
        } catch (RuntimeException invalidMetric) { return null; }
    }
    
    // 为每个session提供锁对象，防止并发发送消息
    private static final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();
    
    // 存储等待响应的请求，key为requestId，value为CompletableFuture
    private static final ConcurrentHashMap<String, CompletableFuture<GostDto>> pendingRequests = new ConcurrentHashMap<>();
    
    // 缓存加密器实例，避免重复创建
    private static final ConcurrentHashMap<String, AESCrypto> cryptoCache = new ConcurrentHashMap<>();
    private static final BrowserMetricOutbox browserOutbox = new BrowserMetricOutbox(
            (session, nodeId) -> nodeId == null ? session.isOpen() && activeSessions.contains(session) : canViewNode(session, nodeId),
            (session, message) -> {
                // Stamp dispatch time, including time spent waiting in the
                // bounded outbox, so browser clock skew and backlog stay visible.
                JSONObject event = JSONObject.parseObject(message);
                event.put("serverNow", System.currentTimeMillis());
                sendToUser(session, event.toJSONString());
            }, WebSocketServer::cleanupSession);

    /**
     * 加密消息包装器
     */
    public static class EncryptedMessage {
        private boolean encrypted;
        private String data;
        private Long timestamp;

        // getters and setters
        public boolean isEncrypted() { return encrypted; }
        public void setEncrypted(boolean encrypted) { this.encrypted = encrypted; }
        public String getData() { return data; }
        public void setData(String data) { this.data = data; }
        public Long getTimestamp() { return timestamp; }
        public void setTimestamp(Long timestamp) { this.timestamp = timestamp; }
    }

    //接受客户端消息
    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) {
        try {
            // Dashboard sockets are read-only. Only authenticated Agent sockets
            // may submit metrics or complete pending node commands.
            if (!Objects.equals(session.getAttributes().get("type"), "1")) return;
            if (StringUtils.isNoneBlank(message.getPayload())) {
                
                String id = session.getAttributes().get("id").toString();
                String type = session.getAttributes().get("type").toString();
                String nodeSecret = (String) session.getAttributes().get("nodeSecret");

                // 尝试解密消息
                String decryptedPayload = decryptMessageIfNeeded(message.getPayload(), nodeSecret);

                JSONObject nodeMetric = Objects.equals(type, "1") ? tryParseJson(decryptedPayload) : null;
                if (isNodeMetricReport(nodeMetric)) {
                    // Only the Agent's metric heartbeat needs an acknowledgement.
                    // Do not use substring matching here: a command response can
                    // legitimately contain fields with metric-like names.
                    sendToUser(session, "{\"type\":\"call\"}", nodeSecret);

                    publishNodeMetric(Long.valueOf(id), session, nodeMetric);
                } else if (decryptedPayload.contains("requestId")) {
                    // 处理命令响应消息
                    try {
                        JSONObject responseJson = JSONObject.parseObject(decryptedPayload);
                        String requestId = responseJson.getString("requestId");
                        String responseMessage = responseJson.getString("message");
                        String responseType = responseJson.getString("type");
                        if ("GetOutboundRoutesResponse".equals(responseType)) {
                            log.debug("收到节点 {} 出站路由统计", id);
                        } else {
                            log.info("收到消息: {}", decryptedPayload);
                        }
                        JSONObject responseData = responseJson.getJSONObject("data");
                        
                        if (requestId != null) {
                            CompletableFuture<GostDto> future = pendingRequests.remove(requestId);

                            if (future != null) {
                                GostDto result = new GostDto();
                                result.setResponseType(responseType);

                                // 根据响应类型处理不同的数据
                                if ("PingResponse".equals(responseType) && responseData != null) {
                                    // 特殊处理ping响应，将完整的响应数据返回
                                    result.setMsg(responseMessage != null ? responseMessage : "OK");
                                    result.setData(responseData); // 保存ping详细结果
                                } else {
                                    // 其他类型的响应
                                    result.setMsg(responseMessage != null ? responseMessage : "无响应消息");
                                    if (responseData != null) {
                                        result.setData(responseData);
                                    }
                                }
                                
                                future.complete(result);
                            }
                        }
                    } catch (Exception e) {
                        log.info("处理响应消息失败: {}", e.getMessage(), e);
                    }
                } else {
                    log.info("收到消息: {}", decryptedPayload);
                }

            }
        } catch (Exception e) {
            log.info("处理WebSocket消息时发生异常: {}", e.getMessage(), e);
        }
    }

    /**
     * 尝试解密消息（如果需要）
     */
    private String decryptMessageIfNeeded(String payload, String nodeSecret) {
        if (payload == null || payload.trim().isEmpty()) {
            return payload;
        }

        try {
            // 尝试解析为加密消息格式
            EncryptedMessage encryptedMessage = JSON.parseObject(payload, EncryptedMessage.class);
            
            if (encryptedMessage.isEncrypted() && encryptedMessage.getData() != null) {
                // 获取或创建加密器
                AESCrypto crypto = getOrCreateCrypto(nodeSecret);
                if (crypto == null) {
                    log.info("⚠️ 收到加密消息但无法创建解密器，使用原始数据");
                    return payload;
                }
                
                // 解密数据
                String decryptedData = crypto.decryptString(encryptedMessage.getData());
                return decryptedData;
            }
        } catch (Exception e) {
            // 解析失败，可能是非加密格式，直接返回原始数据
            log.info("WebSocket消息未加密或解密失败，使用原始数据: {}", e.getMessage());
        }
        
        return payload;
    }

    private static JSONObject tryParseJson(String payload) {
        try {
            return JSONObject.parseObject(payload);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isNodeMetricReport(JSONObject payload) {
        return payload != null
                && payload.containsKey("bytes_received")
                && payload.containsKey("bytes_transmitted")
                && payload.containsKey("cpu_usage");
    }

    private static boolean isDetailedMetricReport(JSONObject payload) {
        // Existing agents do not include metrics_level. Treat them as detailed
        // so an upgraded panel remains compatible with deployed agents.
        return payload == null || !"summary".equalsIgnoreCase(payload.getString("metrics_level"));
    }

    /**
     * 加密消息（如果可能）
     */
    private static String encryptMessageIfPossible(String message, String nodeSecret) {
        if (message == null || nodeSecret == null) {
            return message;
        }

        try {
            AESCrypto crypto = getOrCreateCrypto(nodeSecret);
            if (crypto != null) {
                String encryptedData = crypto.encrypt(message);
                
                // 创建加密消息包装器
                JSONObject encryptedMessage = new JSONObject();
                encryptedMessage.put("encrypted", true);
                encryptedMessage.put("data", encryptedData);
                encryptedMessage.put("timestamp", System.currentTimeMillis());
                
                return encryptedMessage.toJSONString();
            }
        } catch (Exception e) {
            log.info("⚠️ WebSocket消息加密失败，发送原始数据: {}", e.getMessage());
        }

        return message;
    }

    /**
     * 获取或创建加密器实例
     */
    private static AESCrypto getOrCreateCrypto(String secret) {
        if (secret == null || secret.isEmpty()) {
            return null;
        }
        return cryptoCache.computeIfAbsent(secret, AESCrypto::create);
    }

    // 建立连接
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        try {
            String id = session.getAttributes().get("id").toString();
            String type = session.getAttributes().get("type").toString();
            
            if (!Objects.equals(type, "1")) {
                // 网页管理员连接
                activeSessions.add(session);
                replayNodeMetrics(session);
                log.info("管理员连接建立，sessionId: {}", session.getId());
            } else {
                // 客户端节点连接
                Long nodeId = Long.valueOf(id);
                String version = (String) session.getAttributes().get("nodeVersion");
                
                log.info("节点 {} 尝试连接，开始处理连接逻辑", nodeId);
                
                WebSocketSession existingSession = null;
                try {
                synchronized (nodeLifecycleLock(nodeId)) {
                // Serialize connection lifecycle/database status only, never
                // ordinary metric packets or data forwarding.
                existingSession = nodeSessions.get(nodeId);
                if (existingSession != null && existingSession.isOpen()) {
                    log.info("节点 {} 已有连接存在: {}，新连接将覆盖旧连接", nodeId, existingSession.getId());
                    // 清理旧连接的锁对象
                    sessionLocks.remove(existingSession.getId());
                }
                
                // 直接覆盖会话映射（不主动关闭旧连接，让它自然断开）
                latestNodeMetrics.remove(nodeId);
                nodeSessions.put(nodeId, session);
                
                // 更新节点状态为在线
                Node node = nodeService.getById(nodeId);
                if (node != null) {
                    if (nodeService.isManagedPoolNode(nodeId)) managedPoolNodes.add(nodeId);
                    // 更新状态和版本信息
                    node.setStatus(1);
                    if (version != null) {
                        node.setVersion(version);
                    }
                    boolean updateResult = nodeService.updateById(node);
                    
                    if (updateResult) {
                        log.info("节点 {} 连接建立成功，状态更新为在线，版本: {}", nodeId, version);
                        
                        // 广播节点上线状态给所有管理员
                        JSONObject res = new JSONObject();
                        res.put("id", id);
                        res.put("type", "status");
                        res.put("data", 1);
                        res.put("connectionId", session.getId());
                        broadcastNodeMessage(nodeId, res.toJSONString(), false);

                        // config.json 会在重装 agent 时被重新创建，协议开关会回到
                        // 默认值。面板中的节点设置才是权威来源：连接建立后自动下发
                        // 一次，避免用户必须打开节点页面再保存才能恢复。
                        syncNodeProtocolSettings(node);
                    } else {
                        log.info("节点 {} 状态更新失败", nodeId);
                    }
                } else {
                    log.info("节点 {} 不存在，无法更新状态", nodeId);
                    // 移除无效的会话
                    nodeSessions.remove(nodeId, session);
                    removeNodeMetric(nodeId, session);
                }
                }
                } finally {
                    // A transport close can call back into the lifecycle.
                    // Perform that I/O after releasing the stripe lock.
                    if (existingSession != null && existingSession != session && existingSession.isOpen()) {
                        try { existingSession.close(); }
                        catch (Exception failure) { log.debug("关闭节点 {} 旧连接失败", nodeId, failure); }
                    }
                }
            }

        } catch (Exception e) {
            log.info("建立连接时发生异常: {}", e.getMessage(), e);
            // 异常情况下，确保清理会话
            try {
                String id = session.getAttributes().get("id").toString();
                String type = session.getAttributes().get("type").toString();
                if (Objects.equals(type, "1")) {
                    Long nodeId = Long.valueOf(id);
                    synchronized (nodeLifecycleLock(nodeId)) {
                        nodeSessions.remove(nodeId, session);
                        removeNodeMetric(nodeId, session);
                    }
                    log.info("由于异常，移除节点 {} 的会话", nodeId);
                }
            } catch (Exception cleanupException) {
                log.info("清理异常会话时出错: {}", cleanupException.getMessage());
            }
        }
    }

    /**
     * 将面板保存的协议设置同步到刚连接的节点。
     * 仅写 agent 的本地开关，不会增删服务、转发、隧道或数据库记录。
     */
    private void syncNodeProtocolSettings(Node node) {
        final int http = node.getHttp() == null ? 0 : node.getHttp();
        final int tls = node.getTls() == null ? 0 : node.getTls();
        final int socks = node.getSocks() == null ? 0 : node.getSocks();
        final Long nodeId = node.getId();

        CompletableFuture.runAsync(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("http", http);
                req.put("tls", tls);
                req.put("socks", socks);
                GostDto result = send_msg(nodeId, req, "SetProtocol");
                if (result == null || !Objects.equals(result.getMsg(), "OK")) {
                    log.warn("节点 {} 协议设置自动同步失败: {}", nodeId,
                            result == null ? "无响应" : result.getMsg());
                } else {
                    log.info("节点 {} 协议设置已自动同步", nodeId);
                }
            } catch (Exception e) {
                log.warn("节点 {} 协议设置自动同步异常: {}", nodeId, e.getMessage());
            }
        }, CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS));
    }

    // 连接关闭后
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        try {
            String id = session.getAttributes().get("id").toString();
            String type = session.getAttributes().get("type").toString();
            String sessionId = session.getId();
            
            log.info("连接关闭，ID: {}, 类型: {}, 状态: {}", id, type, status);
            
            if (!Objects.equals(type, "1")) {
                // 管理员连接关闭
                boolean removed = activeSessions.remove(session);
                browserOutbox.remove(session);
                log.info("管理员连接关闭，sessionId: {}, 移除结果: {}", sessionId, removed);
            } else {
                // 客户端节点连接关闭
                Long nodeId = Long.valueOf(id);
                synchronized (nodeLifecycleLock(nodeId)) {
                
                // 验证当前会话是否还是活跃会话（关键：这里会自动过滤掉被覆盖的旧连接）
                WebSocketSession currentSession = nodeSessions.get(nodeId);
                if (currentSession == null || !currentSession.equals(session)) {
                    log.info("节点 {} 连接关闭，但已有新连接或会话不匹配，跳过状态更新", nodeId);
                    sessionLocks.remove(sessionId);
                    return;
                }
                
                log.info("节点 {} 当前活跃连接关闭，开始验证并更新状态", nodeId);
                
                    if (!nodeSessions.remove(nodeId, session)) return;
                    removeNodeMetric(nodeId, session);
                    
                    // 更新节点状态为离线
                    Node node = nodeService.getById(nodeId);
                    if (node != null) {
                        node.setStatus(0);
                        boolean updateResult = nodeService.updateById(node);
                        
                        if (updateResult) {
                            log.info("节点 {} 状态更新为离线成功", nodeId);
                            
                            JSONObject res = new JSONObject();
                            res.put("id", id);
                            res.put("type", "status");
                            res.put("data", 0);
                            broadcastNodeMessage(nodeId, res.toJSONString(), false);
                        } else {
                            log.info("节点 {} 状态更新为离线失败", nodeId);
                        }
                    } else {
                        log.info("节点 {} 不存在，无法更新离线状态", nodeId);
                    }
                }
            }
            
            // 清理session锁对象
            sessionLocks.remove(sessionId);

        } catch (Exception e) {
            log.info("关闭连接时发生异常: {}", e.getMessage(), e);
        }
    }

    // 点对点发送消息
    @SneakyThrows
    public static void sendToUser(WebSocketSession socketSession, String message) {
        sendToUser(socketSession, message, null);
    }

    // 点对点发送消息（支持加密）
    @SneakyThrows
    public static void sendToUser(WebSocketSession socketSession, String message, String nodeSecret) {
        if (socketSession != null && socketSession.isOpen()) {
            String sessionId = socketSession.getId();
            Object lock = sessionLocks.computeIfAbsent(sessionId, k -> new Object());
            
            synchronized (lock) {
                try {
                    if (socketSession.isOpen()) {
                        // 如果是节点连接且有密钥，尝试加密消息
                        String finalMessage = message;
                        if (nodeSecret != null && !nodeSecret.isEmpty()) {
                            String type = (String) socketSession.getAttributes().get("type");
                            if ("1".equals(type)) { // 节点连接
                                finalMessage = encryptMessageIfPossible(message, nodeSecret);
                            }
                        }
                        socketSession.sendMessage(new TextMessage(finalMessage));
                    }
                } catch (Exception e) {
                    log.info("发送WebSocket消息失败 [sessionId={}]: {}", sessionId, e.getMessage());
                    cleanupSession(socketSession);
                }
            }
        } else {
            cleanupSession(socketSession);
        }
    }
    
    /**
     * 清理失效的session，自动识别是节点session还是管理员session
     */
    private static void cleanupSession(WebSocketSession session) {
        if (session == null) return;
        browserOutbox.remove(session);
        
        String sessionId = session.getId();
        
        // 清理session锁
        sessionLocks.remove(sessionId);
        
        boolean removedFromAdmin = activeSessions.remove(session);
        
        if (!removedFromAdmin) {
            nodeSessions.entrySet().removeIf(entry -> {
                if (entry.getValue() == session) {
                    removeNodeMetric(entry.getKey(), session);
                    return true;
                }
                return false;
            });
        }
    }

    /**
     * Broadcast a node event only to sessions authorized to see that node.
     * Browser sessions never decide the filter themselves: the handshake stores
     * the role and the allowed node IDs as server-side session attributes.
     */
    private static void broadcastNodeMessage(Long nodeId, String message, boolean detailedMetrics) {
        JSONObject event = tryParseJson(message);
        if (event != null && "status".equals(event.getString("type"))) {
            event.put("reportedAt", System.currentTimeMillis());
            event.put("sequence", metricSequence.incrementAndGet());
            message = event.toJSONString();
        }
        for (WebSocketSession session : activeSessions) {
            if (canViewNode(session, nodeId) && (!detailedMetrics || wantsDetailedMetrics(session))) {
                browserOutbox.offer(session, nodeId, event == null ? 0 : event.getLongValue("sequence"), message, null);
            }
        }
    }

    private static boolean wantsDetailedMetrics(WebSocketSession session) {
        return !"summary".equalsIgnoreCase(String.valueOf(session.getAttributes().get("monitorMetrics")));
    }

    private static void publishNodeMetric(Long nodeId, WebSocketSession source, JSONObject metric) {
        // A replaced Agent may still finish decoding an in-flight packet.
        if (nodeSessions.get(nodeId) != source || Boolean.TRUE.equals(source.getAttributes().get("monitorRetired"))) return;
        final long receivedAt = System.currentTimeMillis();
        final long sequence = metricSequence.incrementAndGet();
        JSONObject summary = new JSONObject();
        summary.put("metrics_level", "summary");
        for (String key : new String[]{"uptime", "bytes_received", "bytes_transmitted", "cpu_usage", "memory_usage"}) {
            if (metric.containsKey(key)) summary.put(key, metric.get(key));
        }
        NodeMetricSnapshot snapshot = latestNodeMetrics.compute(nodeId, (ignored, previous) -> {
            if (nodeSessions.get(nodeId) != source || Boolean.TRUE.equals(source.getAttributes().get("monitorRetired"))) return previous;
            JSONObject detail = new JSONObject();
            if (!isDetailedMetricReport(metric) && previous != null && previous.sessionId().equals(source.getId())) {
                detail.putAll(previous.detail());
            }
            detail.putAll(metric);
            return new NodeMetricSnapshot(source.getId(), summary, detail, receivedAt, sequence);
        });
        if (snapshot == null || !snapshot.sessionId().equals(source.getId()) || nodeSessions.get(nodeId) != source
                || Boolean.TRUE.equals(source.getAttributes().get("monitorRetired"))) return;
        for (WebSocketSession browser : activeSessions) {
            if (canViewNode(browser, nodeId)) sendMetric(browser, nodeId, snapshot, metric);
        }
    }

    private static void sendMetric(WebSocketSession browser, Long nodeId, NodeMetricSnapshot snapshot, JSONObject liveMetric) {
        browserOutbox.offer(browser, nodeId, snapshot.sequence(), metricEvent(browser, nodeId, snapshot, liveMetric),
                () -> metricEvent(browser, nodeId, snapshot, null));
    }

    private static String metricEvent(WebSocketSession browser, Long nodeId, NodeMetricSnapshot snapshot, JSONObject liveMetric) {
        JSONObject event = new JSONObject();
        event.put("id", nodeId);
        event.put("type", "info");
        JSONObject payload = wantsDetailedMetrics(browser)
                ? (liveMetric == null ? snapshot.detail() : liveMetric) : snapshot.summary();
        event.put("data", payload.toJSONString());
        event.put("reportedAt", snapshot.receivedAt());
        event.put("serverNow", System.currentTimeMillis());
        event.put("sequence", snapshot.sequence());
        event.put("connectionId", snapshot.sessionId());
        event.put("snapshot", liveMetric == null);
        return event.toJSONString();
    }

    private static void replayNodeMetrics(WebSocketSession browser) {
        latestNodeMetrics.forEach((nodeId, snapshot) -> {
            WebSocketSession source = nodeSessions.get(nodeId);
            if (source != null && source.isOpen() && source.getId().equals(snapshot.sessionId())
                    && !Boolean.TRUE.equals(source.getAttributes().get("monitorRetired"))
                    && System.currentTimeMillis() - snapshot.receivedAt() <= MAX_SNAPSHOT_AGE_MS
                    && canViewNode(browser, nodeId)) {
                sendMetric(browser, nodeId, snapshot, null);
            }
        });
        // Distinguish an established monitoring socket with no samples yet
        // from a ticket/network failure. Older clients safely ignore this type.
        JSONObject ready = new JSONObject();
        ready.put("type", "ready");
        browserOutbox.offer(browser, null, 0, ready.toJSONString(), null);
    }

    private static void removeNodeMetric(Long nodeId, WebSocketSession source) {
        latestNodeMetrics.computeIfPresent(nodeId, (ignored, snapshot) ->
                snapshot.sessionId().equals(source.getId()) ? null : snapshot);
    }

    /** Identity of the current transport, not the long-lived logical node. */
    public static String nodeConnectionIdentity(Long nodeId) {
        WebSocketSession session = nodeSessions.get(nodeId);
        return session != null && session.isOpen() ? session.getId() : null;
    }

    /** Stop monitoring immediately while retaining this transport for cleanup command ACKs. */
    public static void retireNodeMetrics(Long nodeId) {
        synchronized (nodeLifecycleLock(nodeId)) {
        WebSocketSession source = nodeSessions.get(nodeId);
        if (source != null) source.getAttributes().put("monitorRetired", true);
        latestNodeMetrics.remove(nodeId);
        JSONObject offline = new JSONObject();
        offline.put("id", nodeId);
        offline.put("type", "status");
        offline.put("data", 0);
        if (source != null) offline.put("connectionId", source.getId());
        broadcastNodeMessage(nodeId, offline.toJSONString(), false);
        }
        // Retirement is an attribute of the retained transport, not a global
        // node tombstone. Normal transport disposal reclaims it automatically.
    }

    /** Retired nodes lose their active session after best-effort cleanup. */
    public static void closeNodeSession(Long nodeId) {
        latestNodeMetrics.remove(nodeId);
        WebSocketSession session = nodeSessions.remove(nodeId);
        if (session == null) return;
        cleanupSession(session);
        try {
            if (session.isOpen()) session.close(CloseStatus.POLICY_VIOLATION);
        } catch (Exception exception) {
            log.debug("关闭已删除节点 {} 的会话失败", nodeId);
        }
    }

    /** Immediately close dashboard sockets for an account whose JWT was revoked. */
    public static void closeUserSessions(Long userId) {
        if (userId == null) return;
        for (WebSocketSession session : activeSessions) {
            Object id = session.getAttributes().get("id");
            Long sessionUserId = toLong(id);
            if (!userId.equals(sessionUserId)) continue;
            cleanupSession(session);
            try {
                if (session.isOpen()) session.close(CloseStatus.POLICY_VIOLATION);
            } catch (Exception exception) {
                log.debug("关闭已撤销用户 {} 的 WebSocket 失败: {}", userId, exception.getMessage());
            }
        }
    }

    private static Long toLong(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        try {
            return value == null ? null : Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean canViewNode(WebSocketSession session, Long nodeId) {
        if (session == null || nodeId == null || managedPoolNodes.contains(nodeId) || !session.isOpen() || !activeSessions.contains(session)) {
            return false;
        }

        Object expiry = session.getAttributes().get("monitorAccessExpiresAt");
        if (expiry instanceof Number && System.currentTimeMillis() >= ((Number) expiry).longValue()) {
            // A grant expired while this socket was open. Reconnect through the
            // authenticated handshake so its node list is recalculated.
            browserOutbox.discard(session);
            return false;
        }

        Object roleValue = session.getAttributes().get("roleId");
        if (roleValue instanceof Number && ((Number) roleValue).intValue() == 0) {
            return true;
        }
        if ("0".equals(String.valueOf(roleValue))) {
            return true;
        }

        Object allowedValue = session.getAttributes().get("allowedNodeIds");
        return allowedValue instanceof Set
                && ((Set<Long>) allowedValue).contains(nodeId);
    }



    public static GostDto send_msg(Long node_id, Object msg, String type) {
        WebSocketSession nodeSession = nodeSessions.get(node_id);

        if (nodeSession == null) {
            log.info("发送消息失败：节点 {} 不在线或会话不存在", node_id);
            GostDto result = new GostDto();
            result.setMsg("节点不在线");
            return result;
        }

        if (!nodeSession.isOpen()) {
            log.info("发送消息失败：节点 {} 连接已断开，清理会话", node_id);
            nodeSessions.remove(node_id, nodeSession);
            removeNodeMetric(node_id, nodeSession);
            sessionLocks.remove(nodeSession.getId());
            GostDto result = new GostDto();
            result.setMsg("节点连接已断开");
            return result;
        }

        // 生成唯一的请求ID
        String requestId = UUID.randomUUID().toString();
        
        // 创建CompletableFuture用于等待响应
        CompletableFuture<GostDto> future = new CompletableFuture<>();
        pendingRequests.put(requestId, future);
        
        // 获取节点密钥用于加密
        String nodeSecret = (String) nodeSession.getAttributes().get("nodeSecret");

        try {
            JSONObject data = new JSONObject();
            data.put("type", type);
            data.put("data", msg);
            data.put("requestId", requestId);
            sendToUser(nodeSession, data.toJSONString(), nodeSecret);
            GostDto result = future.get(10, TimeUnit.SECONDS);
            
            log.info("成功发送消息到节点 {} 并收到响应: {}", node_id, result.getMsg());
            return result;
            
        } catch (Exception e) {
            // 清理请求和映射关系
            pendingRequests.remove(requestId);

            GostDto result = new GostDto();
            if (e instanceof java.util.concurrent.TimeoutException) {
                result.setMsg("等待响应超时");
                log.info("节点 {} 响应超时，可能存在连接问题", node_id);
            } else {
                result.setMsg("发送消息失败: " + e.getMessage());
                log.info("发送消息到节点 {} 失败: {}", node_id, e.getMessage(), e);
            }
            return result;
        }
    }

    
}
