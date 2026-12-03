package com.admin.service.impl;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.admin.common.constants.AccountAccess;
import com.admin.common.dto.GostDto;
import com.admin.common.dto.NodeDto;
import com.admin.common.dto.NodeInstallCommandDto;
import com.admin.common.dto.NodeUpdateDto;
import com.admin.common.lang.R;
import com.admin.common.service.NodeInstallBootstrapService;
import com.admin.common.service.NodeAgentConfigService;
import com.admin.common.service.TrafficPoolQuota;
import com.admin.common.service.TrafficPoolService;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.WebSocketServer;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelEntryNodeMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.NodeService;
import com.admin.service.TunnelService;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

import jakarta.annotation.Resource;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * <p>
 * 节点服务实现类
 * 提供节点的增删改查功能，包括节点创建、更新、删除和查询操作
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Service
public class NodeServiceImpl extends ServiceImpl<NodeMapper, Node> implements NodeService {

    // ========== 常量定义 ==========
    
    /** 节点默认状态：启用 */
    private static final int NODE_STATUS_ACTIVE = 0;
    
    /** 成功响应消息 */
    private static final String SUCCESS_CREATE_MSG = "节点创建成功";
    private static final String SUCCESS_UPDATE_MSG = "节点更新成功";
    
    /** 错误响应消息 */
    private static final String ERROR_CREATE_MSG = "节点创建失败";
    private static final String ERROR_UPDATE_MSG = "节点更新失败";
    private static final String ERROR_NODE_NOT_FOUND = "节点不存在";
    
    
    /** 端口范围验证相关消息 */
    private static final String ERROR_PORT_STA_REQUIRED = "起始端口不能为空";
    private static final String ERROR_PORT_END_REQUIRED = "结束端口不能为空";
    private static final String ERROR_PORT_RANGE_INVALID = "端口必须在1-65535范围内";
    private static final String ERROR_PORT_ORDER_INVALID = "结束端口不能小于起始端口";
    private static final String DEFAULT_TCP_TUNING_PROFILE = "balanced";
    private static final String DDNS_RECORD_PATTERN = "(?i)^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$";

    // ========== 依赖注入 ==========
    
    @Resource
    private UserMapper userMapper;

    @Resource
    private NodeInstallBootstrapService installBootstrapService;

    @Resource
    private NodeAgentConfigService agentConfigService;

    @Resource @Lazy
    private TrafficPoolService trafficPools;

    @Resource
    private TrafficPoolQuota providerQuota;

    @Resource
    private com.admin.common.service.AirportReporterInstaller airportReporterInstaller;

    @Resource
    private TunnelEntryNodeMapper tunnelEntryNodeMapper;

    @Resource
    @Lazy
    private TunnelService tunnelService;

    @Resource
    @Lazy
    private com.admin.common.service.NodeDeletionService nodeDeletionService;

    @Value("${jwt-secret}")
    private String jwtSecret;

    @Value("${agent.install.release:1.4.17}")
    private String agentInstallRelease;

    private volatile AESCrypto ddnsCrypto;

    // ========== 公共接口实现 ==========

    /**
     * 创建新节点
     * 
     * @param nodeDto 节点创建数据传输对象
     * @return 创建结果响应
     */
    @Override
    public R createNode(NodeDto nodeDto) {
        if (AccountAccess.isSelfRegistered(JwtUtil.getRoleIdFromToken())) {
            return R.err(403, "自助注册账号不能创建节点");
        }
        Node node = buildNewNode(nodeDto);
        if (!isAdministrator()) node.setOwnerUserId(currentUserId());
        R installSettings = applyInstallSettings(node, null, nodeDto.getTcpTuningProfile(),
                nodeDto.getTcpTuningAutoEnabled(), nodeDto.getTcpTuningProfileMin(), nodeDto.getTcpTuningProfileMax(),
                nodeDto.getDdnsEnabled(), nodeDto.getCfApiToken(), nodeDto.getCfRecordName());
        if (installSettings.getCode() != 0) {
            return installSettings;
        }
        boolean result = this.save(node);
        return result ? R.ok(SUCCESS_CREATE_MSG) : R.err(ERROR_CREATE_MSG);
    }



    /**
     * 获取所有节点列表
     * 注意：返回结果中会隐藏节点密钥信息
     * 
     * @return 包含所有节点的响应对象
     */
    @Override
    public R getAllNodes() {
        return getNodes(false);
    }

    @Override
    public R getMonitorNodes() {
        return getNodes(true);
    }

    public record TunnelNode(Long id, String name, Integer status, boolean canManage, String pool,
                             boolean poolEnabled, Long usedBytes, Long totalBytes, Long remainingBytes,
                             String trafficSource, boolean stale) { }

    @Override
    public R getTunnelNodes() {
        boolean admin = isAdministrator();
        List<Node> nodes = admin ? list() : getOwnedNodes(currentUserId());
        Map<Long, TrafficPoolService.EntryQuota> quotas = admin ? trafficPools.entryQuotas() : Map.of();
        long now = System.currentTimeMillis();
        return R.ok(nodes.stream().map(node -> {
            var member = quotas.get(node.getId());
            var meter = admin ? providerQuota.quota(node.getServerIp()) : null;
            String pool = member == null ? null : member.pool();
            boolean enabled = member == null || member.enabled();
            if (meter != null) {
                return new TunnelNode(node.getId(), node.getName(), node.getStatus(), true, pool, enabled,
                        meter.usedBytes(), meter.totalBytes(), meter.remainingBytes(), "provider", meter.stale());
            }
            if (member != null && member.quotaBytes() > 0L) {
                return new TunnelNode(node.getId(), node.getName(), node.getStatus(), true, pool, enabled,
                        member.usedBytes(), member.quotaBytes(), Math.max(0L, member.quotaBytes() - member.usedBytes()),
                        "pool", false);
            }
            var sample = WebSocketServer.trafficPoolSample(node.getId(), now);
            Long used = sample == null ? null : sample.rx() + sample.tx();
            return new TunnelNode(node.getId(), node.getName(), node.getStatus(), true, pool, enabled,
                    used, null, null, sample != null ? "network" : null, false);
        }).toList());
    }

    private R getNodes(boolean monitor) {
        boolean administrator = isAdministrator();
        Long userId = currentUserId();
        List<Node> nodeList;
        if (administrator) {
            var query = new QueryWrapper<Node>().notInSql("id","SELECT node_id FROM traffic_pool_host");
            if (monitor) query.notInSql("id","SELECT node_id FROM traffic_pool_member");
            nodeList = this.list(query);
        } else {
            nodeList = getOwnedNodes(userId);
        }
        nodeList.forEach(node -> node.setCanManage(administrator || Objects.equals(node.getOwnerUserId(), userId)));
        hideNodeSecrets(nodeList);
        nodeList.stream().filter(node -> !Boolean.TRUE.equals(node.getCanManage())).forEach(node -> {
            node.setIp(null);
            node.setServerIp(null);
            node.setDdnsRecordName(null);
            node.setDdnsEnabled(null);
            node.setTcpTuningProfile(null);
            node.setTcpTuningAutoEnabled(null);
            node.setTcpTuningProfileMin(null);
            node.setTcpTuningProfileMax(null);
        });
        return R.ok(nodeList);
    }

    private List<Node> getOwnedNodes(Long userId) {
        return list(new QueryWrapper<Node>().eq("owner_user_id", userId)
                .notInSql("id", "SELECT node_id FROM traffic_pool_host")
                .notInSql("id", "SELECT node_id FROM traffic_pool_member"));
    }

    /**
     * 更新节点信息
     * 
     * @param nodeUpdateDto 节点更新数据传输对象
     * @return 更新结果响应
     */
    @Override
    public R updateNode(NodeUpdateDto nodeUpdateDto) {
        // 1. 验证节点是否存在
        Node node = this.getById(nodeUpdateDto.getId());
        if (node == null) {
            return R.err(ERROR_NODE_NOT_FOUND);
        }
        if (!canManage(node)) return R.err(403, "只能修改自己创建的节点");

        // Validate the entire request before sending any live protocol command.
        Node updateNode = buildUpdateNode(nodeUpdateDto);
        R installSettings = applyInstallSettings(updateNode, node, nodeUpdateDto.getTcpTuningProfile(),
                nodeUpdateDto.getTcpTuningAutoEnabled(), nodeUpdateDto.getTcpTuningProfileMin(), nodeUpdateDto.getTcpTuningProfileMax(),
                nodeUpdateDto.getDdnsEnabled(), nodeUpdateDto.getCfApiToken(), nodeUpdateDto.getCfRecordName());
        if (installSettings.getCode() != 0) return installSettings;
        for (Integer flag : new Integer[]{nodeUpdateDto.getHttp(), nodeUpdateDto.getTls(), nodeUpdateDto.getSocks()}) {
            if (flag != null && flag != 0 && flag != 1) return R.err("协议开关只能为 0 或 1");
        }

        //1.1 如果节点在线 且传入更新的 http/tls/socks 任意一项与数据库不一致，则通过 WS 通知节点更新设置
        boolean online = node.getStatus() != null && node.getStatus() == 1;
        Integer newHttp = nodeUpdateDto.getHttp();
        Integer newTls = nodeUpdateDto.getTls();
        Integer newSocks = nodeUpdateDto.getSocks();

        boolean httpChanged = newHttp != null && !newHttp.equals(node.getHttp());
        boolean tlsChanged = newTls != null && !newTls.equals(node.getTls());
        boolean socksChanged = newSocks != null && !newSocks.equals(node.getSocks());

        if (online && (httpChanged || tlsChanged || socksChanged)) {
            JSONObject req = new JSONObject();
            // SetProtocol is a complete snapshot on legacy agents: omitted/null
            // fields become zero, so preserve fields absent from a partial edit.
            req.put("http", newHttp != null ? newHttp : Objects.requireNonNullElse(node.getHttp(), 0));
            req.put("tls", newTls != null ? newTls : Objects.requireNonNullElse(node.getTls(), 0));
            req.put("socks", newSocks != null ? newSocks : Objects.requireNonNullElse(node.getSocks(), 0));

            GostDto gostResult = WebSocketServer.send_msg(node.getId(), req, "SetProtocol");
            if (gostResult == null) return R.err("节点未确认协议设置，请稍后重试");
            if (!Objects.equals(gostResult.getMsg(), "OK")){
                return R.err(gostResult.getMsg());
            }
        }


        // 2. 保存成功后才传播相关隧道和运行设置
        boolean result = this.updateById(updateNode);
        if (!result) return R.err(ERROR_UPDATE_MSG);

        // 更新隧道入口ip
        List<Tunnel> inNodeId = tunnelService.list(new QueryWrapper<Tunnel>().eq("in_node_id", updateNode.getId()));
        if (!inNodeId.isEmpty()) {
            List<Tunnel> singleIngressTunnels = inNodeId.stream()
                    .filter(tunnel -> isSingleIngressTunnel(tunnel))
                    .collect(Collectors.toList());
            for (Tunnel tunnel : singleIngressTunnels) {
                tunnel.setInIp(updateNode.getIp());
            }
            if (!singleIngressTunnels.isEmpty()) {
                tunnelService.updateBatchById(singleIngressTunnels);
            }
        }

        // 更新服务器出口ip
        List<Tunnel> outNodeId = tunnelService.list(new QueryWrapper<Tunnel>().eq("out_node_id", updateNode.getId()));
        if (!outNodeId.isEmpty()) {
            for (Tunnel tunnel : outNodeId) {
                tunnel.setOutIp(updateNode.getServerIp());
            }
            tunnelService.updateBatchById(outNodeId);
        }

        agentConfigService.requestSync(node.getId());
        return R.ok(SUCCESS_UPDATE_MSG);
    }

    /**
     * A multi-ingress tunnel stores its public addresses independently of a
     * node's management address. Editing a node must never overwrite those
     * user-configured addresses. The comma check keeps older data safe even
     * before the relation-table migration has run.
     */
    private boolean isSingleIngressTunnel(Tunnel tunnel) {
        if (tunnel.getInIp() != null && tunnel.getInIp().contains(",")) {
            return false;
        }
        return tunnelEntryNodeMapper.selectCount(
                new QueryWrapper<com.admin.entity.TunnelEntryNode>().eq("tunnel_id", tunnel.getId())) <= 1;
    }

    /**
     * 删除节点
     * 同时删除关联隧道与转发，不等待节点在线确认。
     * 
     * @param id 节点ID
     * @return 删除结果响应
     */
    @Override
    public R deleteNode(Long id) {
        return nodeDeletionService.deleteNode(id);
    }

    /**
     * 根据ID获取节点信息
     * 
     * @param id 节点ID
     * @return 节点对象
     * @throws RuntimeException 当节点不存在时抛出异常
     */
    @Override
    public Node getNodeById(Long id) {
        Node node = this.getById(id);
        if (node == null) {
            throw new RuntimeException(ERROR_NODE_NOT_FOUND);
        }
        return node;
    }

    // ========== 私有辅助方法 ==========

    /**
     * 构建新节点对象
     * 
     * @param nodeDto 节点创建DTO
     * @return 构建完成的节点对象
     */
    private Node buildNewNode(NodeDto nodeDto) {
        Node node = new Node();
        BeanUtils.copyProperties(nodeDto, node);
        
        // 验证端口范围
        validatePortRange(node.getPortSta(), node.getPortEnd());
        
        // 设置默认属性
        node.setSecret(IdUtil.simpleUUID());
        node.setStatus(NODE_STATUS_ACTIVE);
        
        // 设置时间戳
        long currentTime = System.currentTimeMillis();
        node.setCreatedTime(currentTime);
        node.setUpdatedTime(currentTime);
        
        return node;
    }

    /**
     * 构建节点更新对象
     * 
     * @param nodeUpdateDto 节点更新DTO
     * @return 构建完成的更新对象
     */
    private Node buildUpdateNode(NodeUpdateDto nodeUpdateDto) {
        Node node = new Node();
        node.setId(nodeUpdateDto.getId());
        node.setName(nodeUpdateDto.getName());
        node.setIp(nodeUpdateDto.getIp());
        node.setServerIp(nodeUpdateDto.getServerIp());
        node.setPortSta(nodeUpdateDto.getPortSta());
        node.setPortEnd(nodeUpdateDto.getPortEnd());
        node.setHttp(nodeUpdateDto.getHttp());
        node.setTls(nodeUpdateDto.getTls());
        node.setSocks(nodeUpdateDto.getSocks());
        // 验证端口范围
        validatePortRange(node.getPortSta(), node.getPortEnd());
        
        node.setUpdatedTime(System.currentTimeMillis());
        return node;
    }

    /**
     * Persists installation preferences at node creation/edit time. The token
     * is encrypted with a key derived from the panel JWT secret, so the node
     * table and API responses never contain the plaintext Cloudflare token.
     */
    private R applyInstallSettings(Node target, Node existing, String requestedProfile,
                                   Boolean requestedAutoEnabled, String requestedProfileMin, String requestedProfileMax,
                                   Boolean requestedDdnsEnabled, String requestedToken,
                                   String requestedRecordName) {
        String profile = requestedProfile == null
                ? (existing == null ? DEFAULT_TCP_TUNING_PROFILE : existing.getTcpTuningProfile())
                : requestedProfile;
        profile = normalizeTcpTuningProfile(profile);
        if (profile == null) {
            return R.err("TCP 调优档位无效");
        }
        target.setTcpTuningProfile(profile);

        boolean autoEnabled = requestedAutoEnabled != null
                ? requestedAutoEnabled
                : existing != null && Integer.valueOf(1).equals(existing.getTcpTuningAutoEnabled());
        target.setTcpTuningAutoEnabled(autoEnabled ? 1 : 0);
        if (autoEnabled) {
            String rawMinProfile = requestedProfileMin == null
                    ? (existing == null ? null : existing.getTcpTuningProfileMin()) : requestedProfileMin;
            String rawMaxProfile = requestedProfileMax == null
                    ? (existing == null ? null : existing.getTcpTuningProfileMax()) : requestedProfileMax;
            if (StrUtil.isBlank(rawMinProfile) || StrUtil.isBlank(rawMaxProfile)) {
                return R.err("启用动态 TCP 调优时必须选择最低和最高档位");
            }
            String minProfile = normalizeTcpTuningProfile(rawMinProfile);
            String maxProfile = normalizeTcpTuningProfile(rawMaxProfile);
            if (minProfile == null || maxProfile == null) {
                return R.err("启用动态 TCP 调优时必须选择有效的最低和最高档位");
            }
            if (tuningProfileRank(minProfile) > tuningProfileRank(maxProfile)) {
                return R.err("动态 TCP 调优的最低档位不能高于最高档位");
            }
            // The fixed value remains a safe fallback for older installation
            // commands and when an administrator later disables dynamic mode.
            target.setTcpTuningProfile(maxProfile);
            target.setTcpTuningProfileMin(minProfile);
            target.setTcpTuningProfileMax(maxProfile);
        } else {
            target.setTcpTuningProfileMin(null);
            target.setTcpTuningProfileMax(null);
        }

        boolean enabled = requestedDdnsEnabled != null
                ? requestedDdnsEnabled
                : existing != null && Integer.valueOf(1).equals(existing.getDdnsEnabled());
        target.setDdnsEnabled(enabled ? 1 : 0);
        if (!enabled) {
            target.setDdnsToken(null);
            target.setDdnsRecordName(null);
            return R.ok();
        }

        String recordName = StrUtil.isBlank(requestedRecordName)
                ? (existing == null ? null : existing.getDdnsRecordName())
                : requestedRecordName.trim().toLowerCase();
        if (StrUtil.isBlank(recordName) || !recordName.matches(DDNS_RECORD_PATTERN)) {
            return R.err("启用 DDNS 时必须填写有效的完整记录域名");
        }

        String encryptedToken;
        if (StrUtil.isBlank(requestedToken)) {
            encryptedToken = existing == null ? null : existing.getDdnsToken();
        } else {
            if (requestedToken.contains("\n") || requestedToken.contains("\r")) {
                return R.err("Cloudflare API Token 格式无效");
            }
            try {
                encryptedToken = getDdnsCrypto().encrypt(requestedToken.trim());
            } catch (RuntimeException exception) {
                return R.err("DDNS Token 加密失败，请检查面板密钥配置");
            }
        }
        if (StrUtil.isBlank(encryptedToken)) {
            return R.err("启用 DDNS 时必须填写 Cloudflare API Token");
        }

        target.setDdnsToken(encryptedToken);
        target.setDdnsRecordName(recordName);
        return R.ok();
    }

    private String normalizeTcpTuningProfile(String profile) {
        if (StrUtil.isBlank(profile)) {
            return DEFAULT_TCP_TUNING_PROFILE;
        }
        String normalized = profile.trim().toLowerCase();
        if ("tiny".equals(normalized) || "small".equals(normalized)
                || "balanced".equals(normalized) || "standard".equals(normalized)) {
            return normalized;
        }
        return null;
    }

    private int tuningProfileRank(String profile) {
        if ("tiny".equals(profile)) {
            return 1;
        }
        if ("small".equals(profile)) {
            return 2;
        }
        if ("balanced".equals(profile)) {
            return 3;
        }
        if ("standard".equals(profile)) {
            return 4;
        }
        return 0;
    }

    private AESCrypto getDdnsCrypto() {
        AESCrypto crypto = ddnsCrypto;
        if (crypto == null) {
            synchronized (this) {
                crypto = ddnsCrypto;
                if (crypto == null) {
                    crypto = new AESCrypto(jwtSecret + ":node-ddns:v1");
                    ddnsCrypto = crypto;
                }
            }
        }
        return crypto;
    }

    private String decryptDdnsToken(String encryptedToken) {
        try {
            return getDdnsCrypto().decryptString(encryptedToken);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /**
     * 隐藏节点列表中的密钥信息
     * 
     * @param nodeList 节点列表
     */
    private void hideNodeSecrets(List<Node> nodeList) {
        nodeList.forEach(node -> {
            node.setSecret(null);
            node.setDdnsToken(null);
        });
    }


    /**
     * 获取节点安装命令
     * 根据节点信息生成对应的安装命令
     * 
     * @param id 节点ID
     * @return 包含安装命令的响应对象
     */
    @Override
    public R getInstallCommand(NodeInstallCommandDto commandDto) {
        // 1. 验证节点是否存在
        Node node = this.getById(commandDto.getId());
        if (node == null) {
            return R.err(ERROR_NODE_NOT_FOUND);
        }
        if (!canManage(node)) return R.err(403, "只能获取自己创建的节点安装命令");

        // Validate settings before issuing a reusable, install-only capability.
        R installation = buildInstallCommand(node, commandDto);
        if (installation.getCode() != 0) return installation;
        if (StrUtil.isBlank(node.getSecret())) return R.err("该节点密钥无效，请重新创建节点");
        User issuer = userMapper.selectById(currentUserId());
        if (issuer == null || !Objects.equals(issuer.getStatus(), 1)) {
            return R.err(403, "当前账号无法获取安装命令");
        }
        String origin = normalizePanelUrl(commandDto.getPanelUrl());
        String token = NodeAgentConfigService.installKey(node);
        // A fixed Git bootstrap entry fetches the currently pinned release and
        // node configuration from the panel. No user session or configuration
        // value participates in the installation identity.
        return R.ok("(f=$(mktemp) || exit; trap 'rm -f \"$f\"' EXIT; curl -fsSL --retry 3 "
                + "https://raw.githubusercontent.com/kfcv301-maker/ix/main/node_install.sh"
                + " -o \"$f\" && bash \"$f\" --panel " + shellQuote(origin)
                + " --node-id " + node.getId() + " --install-key " + shellQuote(token) + ")");
    }

    @Override
    public String getReusableInstallScript(Long nodeId, Long issuerId, String panelUrl, String installToken) {
        if (nodeId == null || issuerId == null || installToken == null
                || !installToken.matches("[A-Za-z0-9_-]{43}")) return null;
        String origin = normalizePanelUrl(panelUrl);
        if (origin == null) return null;
        Node node = this.getById(nodeId);
        User issuer = userMapper.selectById(issuerId);
        if (node == null || StrUtil.isBlank(node.getSecret()) || issuer == null
                || !Objects.equals(issuer.getStatus(), 1)
                || !(Objects.equals(issuer.getRoleId(), 0) || Objects.equals(node.getOwnerUserId(), issuer.getId()))) return null;
        String expected = reusableInstallToken(node, issuer, origin);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                installToken.getBytes(StandardCharsets.US_ASCII))) return null;
        NodeInstallCommandDto request = new NodeInstallCommandDto();
        request.setId(nodeId); request.setPanelUrl(origin);
        R result = buildInstallCommand(node, request);
        return result.getCode() == 0 ? "#!/usr/bin/env bash\n" + result.getData() + "\n" : null;
    }

    private String reusableInstallToken(Node node, User issuer, String origin) {
        String message = "node-install:v1:" + node.getId() + ":" + node.getSecret() + ":" + issuer.getId()
                + ":" + (issuer.getTokenVersion() == null ? 0 : issuer.getTokenVersion()) + ":" + origin;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot generate node install capability", exception);
        }
    }

    @Override
    public String claimInstallScript(String bootstrapToken) {
        NodeInstallBootstrapService.PendingInstall install = installBootstrapService.claim(bootstrapToken);
        if (install == null) return null;
        Node node = this.getById(install.nodeId());
        User issuer = userMapper.selectById(install.issuerId());
        if (node == null || !install.matchesNodeSecret(node.getSecret()) || issuer == null
                || !Objects.equals(issuer.getStatus(), 1)
                || (issuer.getTokenVersion() == null ? 0 : issuer.getTokenVersion()) != install.tokenVersion()
                || !(Objects.equals(issuer.getRoleId(), 0) || Objects.equals(node.getOwnerUserId(), issuer.getId()))) {
            return null;
        }
        NodeInstallCommandDto request = new NodeInstallCommandDto();
        request.setId(node.getId());
        request.setPanelUrl(install.panelUrl());
        R result = buildInstallCommand(node, request);
        return result.getCode() == 0 ? "#!/usr/bin/env bash\n" + result.getData() + "\n" : null;
    }

    private boolean isAdministrator() {
        return Objects.equals(JwtUtil.getRoleIdFromToken(), 0);
    }

    private Long currentUserId() {
        return Long.valueOf(JwtUtil.getUserIdFromToken());
    }

    private boolean canManage(Node node) {
        return !isManagedPoolNode(node.getId()) && baseMapper.countPoolMembership(node.getId()) == 0
                && (isAdministrator() || Objects.equals(node.getOwnerUserId(), currentUserId()));
    }

    @Override
    public boolean isManagedPoolNode(Long id) {
        return baseMapper.countPoolHost(id) != 0;
    }

    @Override
    public String poolAgentInstaller(Node node, String panelUrl) {
        String origin = normalizePanelUrl(panelUrl);
        if (origin == null || !origin.startsWith("https://") || !origin.equals(panelUrl)) {
            throw new IllegalArgumentException("请通过 HTTPS 面板安装流量池节点");
        }
        NodeInstallCommandDto request = new NodeInstallCommandDto();
        request.setId(node.getId());
        request.setPanelUrl(origin);
        R result = buildInstallCommand(node, request);
        if (result.getCode() != 0) throw new IllegalStateException("节点安装版本配置无效");
        return (String) result.getData();
    }

    /**
     * 构建节点安装命令
     * 
     * @param node 节点对象
     * @return 格式化的安装命令
     */
    private R buildInstallCommand(Node node, NodeInstallCommandDto commandDto) {
        String panelUrl = normalizePanelUrl(commandDto.getPanelUrl());
        if (panelUrl == null) {
            return R.err("无法识别当前面板地址，请从有效的 HTTP/HTTPS 面板页面重新获取命令");
        }

        StringBuilder command = new StringBuilder();
        String release = agentInstallRelease == null ? "" : agentInstallRelease.trim();
        if (!release.matches("[0-9]+(?:\\.[0-9]+){1,3}")) {
            return R.err("节点安装版本配置无效");
        }
        
        // The release asset is pinned by the reviewed panel version. Do not
        // execute a mutable branch script as root on a remote node.
        String releaseUrl = "https://github.com/kfcv301-maker/ix/releases/download/" + release;
        command.append("set -eu; agent_installer=$(mktemp); agent_checksum=$(mktemp); ")
               .append("trap 'rm -f \"$agent_installer\" \"$agent_checksum\"' EXIT; ")
               .append("curl -fsSL --retry 3 ").append(releaseUrl).append("/install.sh -o \"$agent_installer\"; ")
               .append("curl -fsSL --retry 3 ").append(releaseUrl).append("/install.sh.sha256 -o \"$agent_checksum\"; ")
               .append("expected=$(awk '{print $1}' \"$agent_checksum\"); ")
               .append("actual=$(sha256sum \"$agent_installer\" | awk '{print $1}'); ")
               .append("[ \"$expected\" = \"$actual\" ] || { echo 'Agent 安装脚本校验失败' >&2; exit 1; }; ")
               .append("AGENT_RELEASE_BASE=")
               .append(shellQuote(releaseUrl))
               .append(" bash \"$agent_installer\" ");
        
        // 前端自动传入当前 HTTPS 域名；节点通过 WSS/HTTPS 访问它，不再依赖公网后端端口。
        // 参数使用单引号转义，避免地址或密钥中的特殊字符破坏安装命令。
        command.append("--panel ").append(shellQuote(panelUrl))
               .append(" --token ").append(shellQuote(node.getSecret()));

        String tcpTuningProfile = normalizeTcpTuningProfile(node.getTcpTuningProfile());
        if (Integer.valueOf(1).equals(node.getTcpTuningAutoEnabled())) {
            String minProfile = normalizeTcpTuningProfile(node.getTcpTuningProfileMin());
            String maxProfile = normalizeTcpTuningProfile(node.getTcpTuningProfileMax());
            if (minProfile == null || maxProfile == null || tuningProfileRank(minProfile) > tuningProfileRank(maxProfile)) {
                return R.err("该节点的动态 TCP 调优上下限无效，请编辑节点后重新保存");
            }
            command.append(" --tcp-auto-tune")
                    .append(" --tcp-profile-min ").append(shellQuote(minProfile))
                    .append(" --tcp-profile-max ").append(shellQuote(maxProfile));
        } else {
            command.append(" --tcp-profile ").append(shellQuote(
                    tcpTuningProfile == null ? DEFAULT_TCP_TUNING_PROFILE : tcpTuningProfile));
        }

        if (Integer.valueOf(1).equals(node.getDdnsEnabled())) {
            String token = decryptDdnsToken(node.getDdnsToken());
            String recordName = node.getDdnsRecordName();
            if (StrUtil.isBlank(token) || StrUtil.isBlank(recordName) || !recordName.matches(DDNS_RECORD_PATTERN)) {
                return R.err("该节点的 DDNS 配置不完整或无法解密，请编辑节点后重新保存");
            }
            command.append(" --cf-api-token ").append(shellQuote(token))
                   .append(" --cf-record ").append(shellQuote(recordName));
        } else {
            command.append(" --disable-ddns");
        }
        if (airportReporterInstaller!=null) command.append(airportReporterInstaller.shell(node.getId()));
        return R.ok(command.toString());
    }

    private String shellQuote(String value) {
        return "'" + (value == null ? "" : value).replace("'", "'\"'\"'") + "'";
    }

    /**
     * 只接受浏览器 origin 形式的面板地址。这样节点始终使用已公开的 HTTPS 域名，
     * 不会把内部 IP、查询参数或路径写进节点安装命令。
     */
    private String normalizePanelUrl(String panelUrl) {
        if (StrUtil.isBlank(panelUrl) || panelUrl.contains("\n") || panelUrl.contains("\r")) {
            return null;
        }
        try {
            URI uri = new URI(panelUrl.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            if (!("https".equals(scheme) || "http".equals(scheme))
                    || StrUtil.isBlank(uri.getHost())
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                return null;
            }
            return new URI(scheme, null, uri.getHost(), uri.getPort(), null, null, null).toString();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * 验证端口范围的有效性
     * 
     * @param portSta 起始端口
     * @param portEnd 结束端口
     * @throws RuntimeException 当端口范围无效时抛出异常
     */
    private void validatePortRange(Integer portSta, Integer portEnd) {
        // 检查起始端口是否为空
        if (portSta == null) {
            throw new RuntimeException(ERROR_PORT_STA_REQUIRED);
        }
        
        // 检查结束端口是否为空
        if (portEnd == null) {
            throw new RuntimeException(ERROR_PORT_END_REQUIRED);
        }
        
        // 检查端口范围是否在有效区间内
        if (portSta < 1 || portSta > 65535 || portEnd < 1 || portEnd > 65535) {
            throw new RuntimeException(ERROR_PORT_RANGE_INVALID);
        }
        
        // 检查端口顺序是否正确
        if (portEnd < portSta) {
            throw new RuntimeException(ERROR_PORT_ORDER_INVALID);
        }
    }

}
