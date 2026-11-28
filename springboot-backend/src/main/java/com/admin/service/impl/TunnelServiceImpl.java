package com.admin.service.impl;

import cn.hutool.core.util.StrUtil;
import com.admin.common.constants.AccountAccess;
import com.admin.common.dto.*;

import com.admin.common.lang.R;
import com.admin.common.service.TrafficPoolQuota;
import com.admin.common.service.UserIngressAddressService;
import com.admin.common.task.TunnelForwardDiagnosisTaskService;
import com.admin.common.utils.GostUtil;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.TcpPingDiagnosisParser;
import com.admin.common.utils.WebSocketServer;
import com.admin.common.utils.UserDiagnosisView;
import com.admin.entity.Forward;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.TunnelEntryDomain;
import com.admin.entity.TunnelEntryNode;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelEntryDomainMapper;
import com.admin.mapper.TunnelEntryNodeMapper;
import com.admin.mapper.UserTunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.ForwardService;
import com.admin.service.NodeService;
import com.admin.service.TunnelService;
import com.admin.service.TunnelEntryDomainService;
import com.admin.service.UserTunnelService;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import lombok.Data;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.annotation.Resource;
import java.net.InetAddress;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

/**
 * <p>
 * 隧道服务实现类
 * 提供隧道的增删改查功能，包括隧道创建、删除和用户权限管理
 * 支持端口转发和隧道转发两种模式
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Service
public class TunnelServiceImpl extends ServiceImpl<TunnelMapper, Tunnel> implements TunnelService {
    @Resource private NodeMapper nodeMapper;
    @Resource private TrafficPoolQuota providerQuota;

    // ========== 常量定义 ==========
    
    /** 隧道类型常量 */
    private static final int TUNNEL_TYPE_PORT_FORWARD = 1;  // 端口转发
    private static final int TUNNEL_TYPE_TUNNEL_FORWARD = 2; // 隧道转发
    
    /** 隧道状态常量 */
    private static final int TUNNEL_STATUS_ACTIVE = 1;      // 启用状态
    
    /** 节点状态常量 */
    private static final int NODE_STATUS_ONLINE = 1;        // 节点在线状态
    
    /** 用户角色常量 */
    private static final int ADMIN_ROLE_ID = 0;             // 管理员角色ID
    
    /** 成功响应消息 */
    private static final String SUCCESS_CREATE_MSG = "隧道创建成功";
    private static final String SUCCESS_DELETE_MSG = "隧道删除成功";
    
    /** 错误响应消息 */
    private static final String ERROR_CREATE_MSG = "隧道创建失败";
    private static final String ERROR_DELETE_MSG = "隧道删除失败";
    private static final String ERROR_TUNNEL_NOT_FOUND = "隧道不存在";
    private static final String ERROR_TUNNEL_NAME_EXISTS = "隧道名称已存在";
    private static final String ERROR_IN_NODE_NOT_FOUND = "入口节点不存在";
    private static final String ERROR_OUT_NODE_NOT_FOUND = "出口节点不存在";
    private static final String ERROR_OUT_NODE_REQUIRED = "出口节点不能为空";
    private static final String ERROR_OUT_PORT_REQUIRED = "出口端口不能为空";
    private static final String ERROR_SAME_NODE_NOT_ALLOWED = "隧道转发模式下，入口和出口不能是同一个节点";
    private static final String ERROR_IN_PORT_RANGE_INVALID = "入口端口开始不能大于结束端口";
    private static final String ERROR_OUT_PORT_RANGE_INVALID = "出口端口开始不能大于结束端口";
    private static final String ERROR_NO_AVAILABLE_TUNNELS = "暂无可用隧道";
    private static final String ERROR_IN_NODE_OFFLINE = "入口节点当前离线，请确保节点正常运行";
    private static final String ERROR_OUT_NODE_OFFLINE = "出口节点当前离线，请确保节点正常运行";
    
    /** 使用检查相关消息 */
    private static final String ERROR_FORWARDS_IN_USE = "该隧道还有 %d 个转发在使用，请先删除相关转发";
    private static final String ERROR_USER_PERMISSIONS_IN_USE = "该隧道还有 %d 个用户权限关联，请先取消用户权限分配";

    // ========== 依赖注入 ==========
    
    @Resource
    UserTunnelMapper userTunnelMapper;

    @Resource
    private UserMapper userMapper;

    @Resource
    private TunnelEntryNodeMapper tunnelEntryNodeMapper;

    @Resource
    private TunnelEntryDomainMapper tunnelEntryDomainMapper;

    @Resource
    private TunnelEntryDomainService tunnelEntryDomainService;

    @Resource
    private UserIngressAddressService userIngressAddressService;

    @Resource
    NodeService nodeService;
    
    @Resource
    ForwardService forwardService;
    
    @Resource
    UserTunnelService userTunnelService;

    @Resource
    private TunnelForwardDiagnosisTaskService tunnelForwardDiagnosisTaskService;

    @Resource
    private com.admin.mapper.NodeDeletionMapper nodeDeletionMapper;

    // ========== 公共接口实现 ==========

    /**
     * 创建隧道
     * 支持端口转发和隧道转发两种模式
     * 
     * @param tunnelDto 隧道创建数据传输对象
     * @return 创建结果响应
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public R createTunnel(TunnelDto tunnelDto) {
        if (AccountAccess.isSelfRegistered(JwtUtil.getRoleIdFromToken())) {
            return R.err(403, "自助注册账号只能使用已授权的隧道");
        }
        List<Long> entryNodeIds = normalizeEntryNodeIds(tunnelDto);
        if (entryNodeIds.isEmpty()) {
            return R.err("请至少选择一个入口节点");
        }
        boolean chained = Objects.equals(tunnelDto.getType(), TUNNEL_TYPE_TUNNEL_FORWARD);
        if (chained && tunnelDto.getOutNodeId() == null) return R.err(ERROR_OUT_NODE_REQUIRED);
        java.util.Set<Long> lockedNodes = new java.util.TreeSet<>(entryNodeIds);
        if (chained) {
            lockedNodes.add(tunnelDto.getOutNodeId());
        }
        boolean admin = isAdministrator();
        for (Long nodeId : lockedNodes) {
            Node node = nodeDeletionMapper.lockTunnelEndpoint(nodeId);
            if (node == null) return R.err("节点不存在或已删除");
            String poolEnabled = nodeMapper.poolMemberEnabled(nodeId);
            boolean pooled = poolEnabled != null || nodeMapper.countPoolHost(nodeId) > 0;
            if (!admin && (pooled || !Objects.equals(node.getOwnerUserId(), currentUserId()))) {
                return R.err(403, "只能使用自己创建的节点");
            }
            if (pooled && chained && nodeId.equals(tunnelDto.getOutNodeId())) {
                return R.err("流量池节点仅可选作入口");
            }
            if (pooled && (!"true".equalsIgnoreCase(poolEnabled) || !Objects.equals(node.getStatus(), 1))) {
                return R.err("流量池入口处于维护或离线状态");
            }
            if (admin && entryNodeIds.contains(nodeId)) {
                var meter = providerQuota.quota(node.getServerIp());
                if (meter != null && !meter.stale() && meter.exhausted()) return R.err("入口节点流量已用完");
            }
        }
        List<String> legacyEntryIps = normalizeEntryIps(tunnelDto);
        String entryDomain = normalizeEntryDomain(tunnelDto.getEntryDomain());
        R entryAddressValidation = validateMultiIngressAddress(entryNodeIds, entryDomain, legacyEntryIps);
        if (entryAddressValidation.getCode() != 0) {
            return entryAddressValidation;
        }
        R accessDomainValidation = tunnelEntryDomainService.validateInitialDomains(
                tunnelDto.getAccessDomains(), tunnelDto.getDefaultAccessDomain());
        if (accessDomainValidation.getCode() != 0) {
            return accessDomainValidation;
        }
        // Keep the first entry in the legacy column. Existing integrations keep
        // working while the relation table is the source of truth for fan-out.
        tunnelDto.setEntryNodeIds(entryNodeIds);
        tunnelDto.setEntryIps(legacyEntryIps);
        tunnelDto.setEntryDomain(entryDomain);
        tunnelDto.setInNodeId(entryNodeIds.get(0));
        // 1. 验证隧道名称唯一性
        R nameValidationResult = validateTunnelNameUniqueness(tunnelDto.getName());
        if (nameValidationResult.getCode() != 0) {
            return nameValidationResult;
        }

        // 2. 验证隧道转发类型的必要参数
        if (tunnelDto.getType() == TUNNEL_TYPE_TUNNEL_FORWARD) {
            R tunnelForwardValidationResult = validateTunnelForwardCreate(tunnelDto);
            if (tunnelForwardValidationResult.getCode() != 0) {
                return tunnelForwardValidationResult;
            }
        }

        // 3. 验证入口节点和端口
        NodeValidationResult inNodeValidation = validateInNode(tunnelDto);
        if (inNodeValidation.isHasError()) {
            return R.err(inNodeValidation.getErrorMessage());
        }

        // 4. 构建隧道实体
        Tunnel tunnel = buildTunnelEntity(tunnelDto, inNodeValidation.getNode());
        if (!isAdministrator()) tunnel.setOwnerUserId(currentUserId());

        // 5. 根据隧道类型设置出口参数
        R outNodeSetupResult = setupOutNodeParameters(tunnel, tunnelDto, inNodeValidation.getNode().getServerIp());
        if (outNodeSetupResult.getCode() != 0) {
            return outNodeSetupResult;
        }

        // 6. 设置默认属性并保存
        setDefaultTunnelProperties(tunnel);
        if (!this.save(tunnel)) {
            return R.err(ERROR_CREATE_MSG);
        }
        if (!saveEntryNodes(tunnel.getId(), entryNodeIds)) {
            throw new IllegalStateException("保存多入口节点关联失败");
        }
        tunnelEntryDomainService.createInitialDomains(
                tunnel.getId(), tunnelDto.getAccessDomains(), tunnelDto.getDefaultAccessDomain());
        if (!isAdministrator()) {
            User user = userMapper.selectById(currentUserId());
            if (user == null || !Objects.equals(user.getStatus(), 1)) {
                throw new IllegalStateException("用户账号不可用");
            }
            UserTunnel grant = new UserTunnel();
            grant.setUserId(user.getId().intValue());
            grant.setTunnelId(tunnel.getId().intValue());
            // Use the same grant defaults as administrator assignment.
            grant.setFlow(100L);
            grant.setInFlow(0L);
            grant.setOutFlow(0L);
            grant.setNum(10);
            grant.setExpTime(AccountAccess.NO_EXPIRY);
            grant.setFlowResetTime(0L);
            grant.setEntryAddressMode("NONE");
            grant.setStatus(1);
            if (userTunnelMapper.insert(grant) != 1) {
                throw new IllegalStateException("保存用户隧道授权失败");
            }
            WebSocketServer.closeUserSessions(user.getId());
        }
        tunnel.setEntryNodeIds(entryNodeIds);
        return R.ok(SUCCESS_CREATE_MSG);
    }

    /**
     * 获取所有隧道列表
     * 
     * @return 包含所有隧道的响应对象
     */
    @Override
    public R getAllTunnels() {
        boolean administrator = isAdministrator();
        Long userId = currentUserId();
        List<Tunnel> tunnelList;
        if (administrator) {
            tunnelList = this.list();
        } else {
            List<Integer> grantIds = userTunnelMapper.selectList(
                    new QueryWrapper<UserTunnel>().eq("user_id", userId)).stream()
                    .map(UserTunnel::getTunnelId).collect(Collectors.toList());
            QueryWrapper<Tunnel> query = new QueryWrapper<>();
            if (grantIds.isEmpty()) query.eq("owner_user_id", userId);
            else query.and(wrapper -> wrapper.eq("owner_user_id", userId)
                    .or(shared -> shared.isNull("owner_user_id").in("id", grantIds)));
            tunnelList = this.list(query);
        }
        tunnelList.forEach(tunnel -> tunnel.setCanManage(administrator || Objects.equals(tunnel.getOwnerUserId(), userId)));
        tunnelList.forEach(this::populateEntryNodeIds);
        if (!administrator) {
            Map<Integer, UserIngressAddressService.Address> addresses = userIngressAddressService.forUser(userId.intValue());
            tunnelList.removeIf(tunnel -> !Boolean.TRUE.equals(tunnel.getCanManage())
                    && !addresses.containsKey(tunnel.getId().intValue()));
            for (Tunnel tunnel : tunnelList) {
                if (Boolean.TRUE.equals(tunnel.getCanManage())) continue;
                UserIngressAddressService.Address address = addresses.get(tunnel.getId().intValue());
                tunnel.setInIp(address.address());
                tunnel.setEntryDomain(address.domain());
                tunnel.setEntryAddressMode(address.mode());
                tunnel.setOutIp(null);
                tunnel.setInterfaceName(null);
                tunnel.setTcpListenAddr(null);
                tunnel.setUdpListenAddr(null);
            }
        }
        return R.ok(tunnelList);
    }

    /**
     * 更新隧道（只允许修改名称、流量计费、端口范围）
     * 
     * @param tunnelUpdateDto 更新数据传输对象
     * @return 更新结果响应
     */
    @Override
    public R updateTunnel(TunnelUpdateDto tunnelUpdateDto) {
        // 1. 验证隧道是否存在
        Tunnel existingTunnel = this.getById(tunnelUpdateDto.getId());
        if (existingTunnel == null) {
            return R.err(ERROR_TUNNEL_NOT_FOUND);
        }
        if (!canManage(existingTunnel)) return R.err(403, "只能修改自己创建的隧道");

        // 2. 验证隧道名称唯一性（排除自身）
        R nameValidationResult = validateTunnelNameUniquenessForUpdate(tunnelUpdateDto.getName(), tunnelUpdateDto.getId());
        if (nameValidationResult.getCode() != 0) {
            return nameValidationResult;
        }
        int up = 0;
        if (!Objects.equals(existingTunnel.getTcpListenAddr(), tunnelUpdateDto.getTcpListenAddr()) ||
                !Objects.equals(existingTunnel.getUdpListenAddr(), tunnelUpdateDto.getUdpListenAddr()) ||
                !Objects.equals(existingTunnel.getProtocol(), tunnelUpdateDto.getProtocol()) ||
                !Objects.equals(existingTunnel.getInterfaceName(), tunnelUpdateDto.getInterfaceName())) {
            up++;
        }


        // 5. 更新允许修改的字段
        existingTunnel.setName(tunnelUpdateDto.getName());
        existingTunnel.setFlow(tunnelUpdateDto.getFlow());
        existingTunnel.setTcpListenAddr(tunnelUpdateDto.getTcpListenAddr());
        existingTunnel.setUdpListenAddr(tunnelUpdateDto.getUdpListenAddr());
        existingTunnel.setTrafficRatio(tunnelUpdateDto.getTrafficRatio());
        existingTunnel.setProtocol(tunnelUpdateDto.getProtocol());
        existingTunnel.setInterfaceName(tunnelUpdateDto.getInterfaceName());
        this.updateById(existingTunnel);
        int err = 0;
        if (up != 0){
            System.out.println("123123");
            List<Forward> tunnel = forwardService.list(new QueryWrapper<Forward>().eq("tunnel_id", tunnelUpdateDto.getId()));
            if (!tunnel.isEmpty()) {
                for (Forward forward : tunnel) {
                    ForwardUpdateDto forwardUpdateDto = new ForwardUpdateDto();
                    forwardUpdateDto.setId(forward.getId());
                    forwardUpdateDto.setUserId(forward.getUserId());
                    forwardUpdateDto.setName(forward.getName());
                    forwardUpdateDto.setTunnelId(forward.getTunnelId());
                    forwardUpdateDto.setRemoteAddr(forward.getRemoteAddr());
                    forwardUpdateDto.setStrategy(forward.getStrategy());
                    forwardUpdateDto.setInPort(forward.getInPort());
                    forwardUpdateDto.setInterfaceName(forward.getInterfaceName());
                    R r = forwardService.updateForward(forwardUpdateDto);
                    if (r.getCode() != 0){
                        err++;
                    }
                }
            }
        }

        if (err != 0) {
            return R.err("隧道信息更新成功，但部分转发同步更新失败");
        }
        return R.ok("隧道更新成功");
    }

    /**
     * 删除隧道
     * 删除前会检查是否有转发或用户权限在使用该隧道
     * 
     * @param id 隧道ID
     * @return 删除结果响应
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public R deleteTunnel(Long id) {
        // Keep the tunnel present until any concurrent grant or purchase has committed.
        Tunnel existing = nodeDeletionMapper.lockTunnel(id);
        if (existing == null) {
            return R.err(ERROR_TUNNEL_NOT_FOUND);
        }
        if (!canManage(existing)) return R.err(403, "只能删除自己创建的隧道");
        if (baseMapper.countPoolTunnel(id)!=0)
            return R.err("该隧道已绑定流量池");
        boolean administrator = isAdministrator();
        Long requesterId = currentUserId();

        // 2. 检查隧道使用情况
        R usageCheckResult = administrator ? checkTunnelUsage(id) : checkForwardUsage(id);
        if (usageCheckResult.getCode() != 0) {
            return usageCheckResult;
        }
        if (!administrator) {
            long otherGrants = userTunnelMapper.selectCount(new QueryWrapper<UserTunnel>()
                    .eq("tunnel_id", id).ne("user_id", currentUserId()));
            if (otherGrants > 0) return R.err("此隧道已分配给其他用户，请联系管理员解除授权");
            userTunnelMapper.delete(new QueryWrapper<UserTunnel>()
                    .eq("tunnel_id", id).eq("user_id", currentUserId()));
        }

        // 3. 执行删除操作
        boolean result = this.removeById(id);
        // Returning an error normally would commit earlier grant deletions.
        if (!result) throw new IllegalStateException(ERROR_DELETE_MSG);
        if (result) {
            // Keep the relation table in step with the legacy tunnel row. This
            // prevents a deleted tunnel from keeping a node falsely "in use".
            tunnelEntryNodeMapper.delete(new QueryWrapper<TunnelEntryNode>().eq("tunnel_id", id));
            tunnelEntryDomainMapper.delete(new QueryWrapper<TunnelEntryDomain>().eq("tunnel_id", id));
        }
        if (!administrator) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { WebSocketServer.closeUserSessions(requesterId); }
        });
        return R.ok(SUCCESS_DELETE_MSG);
    }

    private boolean isAdministrator() {
        return Objects.equals(JwtUtil.getRoleIdFromToken(), ADMIN_ROLE_ID);
    }

    private Long currentUserId() {
        return Long.valueOf(JwtUtil.getUserIdFromToken());
    }

    private boolean canManage(Tunnel tunnel) {
        return isAdministrator() || Objects.equals(tunnel.getOwnerUserId(), currentUserId());
    }

    /**
     * 获取用户可用的隧道列表
     * 管理员可以看到所有启用的隧道，普通用户只能看到有权限的启用隧道
     * 
     * @return 用户可用隧道列表响应
     */
    @Override
    public R userTunnel() {
        UserInfo currentUser = getCurrentUserInfo();
        
        // 根据用户角色获取隧道列表
        List<Tunnel> tunnelEntities = getUserAccessibleTunnels(currentUser);
        
        // 转换为DTO并返回
        List<TunnelListDto> tunnelDtos = convertToTunnelListDtos(tunnelEntities);
        if (currentUser.getRoleId() != ADMIN_ROLE_ID) {
            applyUserEntryAddresses(tunnelDtos, currentUser.getUserId());
        }
        return R.ok(tunnelDtos);
    }

    // ========== 私有辅助方法 ==========

    /**
     * 获取当前用户信息
     * 
     * @return 用户信息对象
     */
    private UserInfo getCurrentUserInfo() {
        Integer roleId = JwtUtil.getRoleIdFromToken();
        Integer userId = JwtUtil.getUserIdFromToken();
        return new UserInfo(userId, roleId);
    }

    /**
     * 验证隧道名称唯一性
     * 
     * @param tunnelName 隧道名称
     * @return 验证结果响应
     */
    private R validateTunnelNameUniqueness(String tunnelName) {
        Tunnel existTunnel = this.getOne(new QueryWrapper<Tunnel>().eq("name", tunnelName));
        if (existTunnel != null) {
            return R.err(ERROR_TUNNEL_NAME_EXISTS);
        }
        return R.ok();
    }

    /**
     * 验证隧道名称唯一性（更新时使用，排除自身）
     * 
     * @param tunnelName 隧道名称
     * @param tunnelId 隧道ID（要排除的隧道）
     * @return 验证结果响应
     */
    private R validateTunnelNameUniquenessForUpdate(String tunnelName, Long tunnelId) {
        QueryWrapper<Tunnel> query = new QueryWrapper<>();
        query.eq("name", tunnelName);
        query.ne("id", tunnelId);  // 排除自身
        Tunnel existTunnel = this.getOne(query);
        if (existTunnel != null) {
            return R.err(ERROR_TUNNEL_NAME_EXISTS);
        }
        return R.ok();
    }



    /**
     * 验证隧道转发创建时的必要参数
     *
     * @param tunnelDto 隧道创建数据传输对象
     * @return 验证结果响应
     */
    private R validateTunnelForwardCreate(TunnelDto tunnelDto) {
        // 验证出口节点不能为空
        if (tunnelDto.getOutNodeId() == null) {
            return R.err(ERROR_OUT_NODE_REQUIRED);
        }
        return R.ok();
    }

    /**
     * 验证入口节点和端口
     * 
     * @param tunnelDto 隧道创建DTO
     * @return 节点验证结果
     */
    private NodeValidationResult validateInNode(TunnelDto tunnelDto) {
        Node primaryNode = null;
        for (Long nodeId : tunnelDto.getEntryNodeIds()) {
            Node node = nodeService.getById(nodeId);
            if (node == null) {
                return NodeValidationResult.error(ERROR_IN_NODE_NOT_FOUND + "：" + nodeId);
            }
            if (!Objects.equals(node.getStatus(), NODE_STATUS_ONLINE)) {
                return NodeValidationResult.error(ERROR_IN_NODE_OFFLINE + "：" + node.getName());
            }
            if (primaryNode == null) {
                primaryNode = node;
            }
        }
        return primaryNode == null
                ? NodeValidationResult.error(ERROR_IN_NODE_NOT_FOUND)
                : NodeValidationResult.success(primaryNode);
    }

    /**
     * 构建隧道实体对象
     * 
     * @param tunnelDto 隧道创建DTO
     * @param inNode 入口节点
     * @return 构建完成的隧道对象
     */
    private Tunnel buildTunnelEntity(TunnelDto tunnelDto, Node inNode) {
        Tunnel tunnel = new Tunnel();
        BeanUtils.copyProperties(tunnelDto, tunnel);
        
        // 设置入口节点信息
        tunnel.setInNodeId(tunnelDto.getInNodeId());
        // Persist the public domain in the existing in_ip column. This keeps
        // all existing forward queries and UI consumers compatible without a
        // schema migration. A domain is an external display/access address;
        // the Agent still receives rules through the selected entry nodes.
        if (tunnelDto.getEntryNodeIds().size() > 1) {
            tunnel.setInIp(StrUtil.isNotBlank(tunnelDto.getEntryDomain())
                    ? tunnelDto.getEntryDomain()
                    : String.join(",", tunnelDto.getEntryIps()));
        } else {
            tunnel.setInIp(inNode.getIp());
        }
        
        // 设置流量计算类型
        tunnel.setFlow(tunnelDto.getFlow());
        
        // 设置流量倍率，如果为空则设置默认值1.0
        if (tunnelDto.getTrafficRatio() != null) {
            tunnel.setTrafficRatio(tunnelDto.getTrafficRatio());
        } else {
            tunnel.setTrafficRatio(new BigDecimal("1.0"));
        }
        
        // 设置协议类型（仅隧道转发需要）
        if (tunnelDto.getType() == TUNNEL_TYPE_TUNNEL_FORWARD) {
            // 隧道转发时，设置协议类型，默认为tls
            String protocol = StrUtil.isNotBlank(tunnelDto.getProtocol()) ? tunnelDto.getProtocol() : "tls";
            tunnel.setProtocol(protocol);
        } else {
            // 端口转发时，协议类型为null
            tunnel.setProtocol(null);
        }
        
        // 设置TCP和UDP监听地址
        tunnel.setTcpListenAddr(StrUtil.isNotBlank(tunnelDto.getTcpListenAddr()) ? 
                               tunnelDto.getTcpListenAddr() : "0.0.0.0");
        tunnel.setUdpListenAddr(StrUtil.isNotBlank(tunnelDto.getUdpListenAddr()) ? 
                               tunnelDto.getUdpListenAddr() : "0.0.0.0");
        
        return tunnel;
    }

    /**
     * 设置出口节点参数
     * 
     * @param tunnel 隧道对象
     * @param tunnelDto 隧道创建DTO
     * @return 设置结果响应
     */
    private R setupOutNodeParameters(Tunnel tunnel, TunnelDto tunnelDto, String server_ip) {
        if (tunnelDto.getType() == TUNNEL_TYPE_PORT_FORWARD) {
            // 端口转发：出口参数使用入口参数
            return setupPortForwardOutParameters(tunnel, tunnelDto, server_ip);
        } else {
            // 隧道转发：需要验证出口参数
            return setupTunnelForwardOutParameters(tunnel, tunnelDto);
        }
    }

    /**
     * 设置端口转发的出口参数
     * 
     * @param tunnel 隧道对象
     * @param tunnelDto 隧道创建DTO
     * @return 设置结果响应
     */
    private R setupPortForwardOutParameters(Tunnel tunnel, TunnelDto tunnelDto, String server_ip) {
        tunnel.setOutNodeId(tunnelDto.getInNodeId());
        tunnel.setOutIp(server_ip);
        return R.ok();
    }

    /**
     * 设置隧道转发的出口参数
     * 
     * @param tunnel 隧道对象
     * @param tunnelDto 隧道创建DTO
     * @return 设置结果响应
     */
    private R setupTunnelForwardOutParameters(Tunnel tunnel, TunnelDto tunnelDto) {
        // 验证出口节点不能为空
        if (tunnelDto.getOutNodeId() == null) {
            return R.err(ERROR_OUT_NODE_REQUIRED);
        }
        
        // 验证入口和出口不能是同一个节点
        if (tunnelDto.getEntryNodeIds().contains(tunnelDto.getOutNodeId())) {
            return R.err(ERROR_SAME_NODE_NOT_ALLOWED);
        }
        
        // 验证协议类型
        String protocol = tunnelDto.getProtocol();
        if (StrUtil.isBlank(protocol)) {
            return R.err("协议类型必选");
        }
        
        // 验证出口节点是否存在
        Node outNode = nodeService.getById(tunnelDto.getOutNodeId());
        if (outNode == null) {
            return R.err(ERROR_OUT_NODE_NOT_FOUND);
        }
        
        // 验证出口节点是否在线
        if (outNode.getStatus() != NODE_STATUS_ONLINE) {
            return R.err(ERROR_OUT_NODE_OFFLINE);
        }
        // 设置出口参数
        tunnel.setOutNodeId(tunnelDto.getOutNodeId());
        tunnel.setOutIp(outNode.getServerIp());
        
        return R.ok();
    }

    private List<Long> normalizeEntryNodeIds(TunnelDto tunnelDto) {
        LinkedHashSet<Long> uniqueIds = new LinkedHashSet<>();
        if (tunnelDto.getEntryNodeIds() != null) {
            for (Long nodeId : tunnelDto.getEntryNodeIds()) {
                if (nodeId != null) {
                    uniqueIds.add(nodeId);
                }
            }
        }
        // Requests from older panels only contain inNodeId.
        if (uniqueIds.isEmpty() && tunnelDto.getInNodeId() != null) {
            uniqueIds.add(tunnelDto.getInNodeId());
        }
        return new ArrayList<>(uniqueIds);
    }

    private List<String> normalizeEntryIps(TunnelDto tunnelDto) {
        if (tunnelDto.getEntryIps() == null) {
            return Collections.emptyList();
        }
        return tunnelDto.getEntryIps().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(StringUtils::isNotBlank)
                .map(this::stripIpv6Brackets)
                .collect(Collectors.toList());
    }

    private String normalizeEntryDomain(String entryDomain) {
        if (StringUtils.isBlank(entryDomain)) {
            return "";
        }
        String normalized = entryDomain.trim().toLowerCase(Locale.ROOT);
        return normalized.endsWith(".")
                ? normalized.substring(0, normalized.length() - 1)
                : normalized;
    }

    private R validateMultiIngressAddress(List<Long> entryNodeIds, String entryDomain, List<String> legacyEntryIps) {
        if (entryNodeIds.size() <= 1) {
            return R.ok();
        }
        if (StringUtils.isNotBlank(entryDomain)) {
            return isValidDomainName(entryDomain)
                    ? R.ok()
                    : R.err("多入口访问域名格式不正确");
        }
        // Compatibility for older panel builds that still submit entryIps.
        // New UI submissions always use one entryDomain instead.
        if (legacyEntryIps.size() != entryNodeIds.size()) {
            return R.err("多入口隧道必须填写一个对外访问域名");
        }
        for (String entryIp : legacyEntryIps) {
            if (!isLiteralIpAddress(entryIp)) {
                return R.err("旧版入口 IP 格式不正确：" + entryIp);
            }
        }
        return R.ok();
    }

    private boolean isValidDomainName(String domain) {
        if (domain.length() > 253 || isLiteralIpAddress(domain)) {
            return false;
        }
        return domain.matches("(?i)^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");
    }

    private String stripIpv6Brackets(String address) {
        return address.startsWith("[") && address.endsWith("]")
                ? address.substring(1, address.length() - 1)
                : address;
    }

    /** Accept IPv4/IPv6 literals only; host names must not silently become public endpoints. */
    private boolean isLiteralIpAddress(String address) {
        if (StringUtils.isBlank(address)) {
            return false;
        }
        boolean ipv4CharactersOnly = address.matches("[0-9.]+");
        boolean ipv6CharactersOnly = address.matches("[0-9a-fA-F:.]+");
        if (!ipv4CharactersOnly && !ipv6CharactersOnly) {
            return false;
        }
        try {
            InetAddress parsed = InetAddress.getByName(address);
            return ipv4CharactersOnly || parsed.getHostAddress().contains(":");
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean saveEntryNodes(Long tunnelId, List<Long> nodeIds) {
        long now = System.currentTimeMillis();
        for (Long nodeId : nodeIds) {
            TunnelEntryNode entryNode = new TunnelEntryNode();
            entryNode.setTunnelId(tunnelId);
            entryNode.setNodeId(nodeId);
            entryNode.setCreatedTime(now);
            entryNode.setUpdatedTime(now);
            entryNode.setStatus(TUNNEL_STATUS_ACTIVE);
            if (tunnelEntryNodeMapper.insert(entryNode) != 1) {
                return false;
            }
        }
        return true;
    }

    private void populateEntryNodeIds(Tunnel tunnel) {
        List<TunnelEntryNode> entries = tunnelEntryNodeMapper.selectList(
                new QueryWrapper<TunnelEntryNode>().eq("tunnel_id", tunnel.getId()).orderByAsc("id"));
        List<Long> nodeIds = entries.stream().map(TunnelEntryNode::getNodeId).collect(Collectors.toList());
        if (nodeIds.isEmpty() && tunnel.getInNodeId() != null) {
            nodeIds = Collections.singletonList(tunnel.getInNodeId());
        }
        tunnel.setEntryNodeIds(nodeIds);
    }

    /**
     * 设置隧道默认属性
     * 
     * @param tunnel 隧道对象
     */
    private void setDefaultTunnelProperties(Tunnel tunnel) {
        tunnel.setStatus(TUNNEL_STATUS_ACTIVE);
        long currentTime = System.currentTimeMillis();
        tunnel.setCreatedTime(currentTime);
        tunnel.setUpdatedTime(currentTime);
    }

    /**
     * 检查隧道是否存在
     * 
     * @param tunnelId 隧道ID
     * @return 隧道是否存在
     */
    private boolean isTunnelExists(Long tunnelId) {
        return this.getById(tunnelId) != null;
    }

    /**
     * 检查隧道使用情况
     * 
     * @param tunnelId 隧道ID
     * @return 检查结果响应
     */
    private R checkTunnelUsage(Long tunnelId) {
        // 检查转发使用情况
        R forwardCheckResult = checkForwardUsage(tunnelId);
        if (forwardCheckResult.getCode() != 0) {
            return forwardCheckResult;
        }

        // 检查用户权限使用情况
        return checkUserPermissionUsage(tunnelId);
    }

    /**
     * 检查转发使用情况
     * 
     * @param tunnelId 隧道ID
     * @return 检查结果响应
     */
    private R checkForwardUsage(Long tunnelId) {
        QueryWrapper<Forward> forwardQuery = new QueryWrapper<>();
        forwardQuery.eq("tunnel_id", tunnelId);
        long forwardCount = forwardService.count(forwardQuery);
        
        if (forwardCount > 0) {
            String errorMsg = String.format(ERROR_FORWARDS_IN_USE, forwardCount);
            return R.err(errorMsg);
        }
        
        return R.ok();
    }

    /**
     * 检查用户权限使用情况
     * 
     * @param tunnelId 隧道ID
     * @return 检查结果响应
     */
    private R checkUserPermissionUsage(Long tunnelId) {
        QueryWrapper<UserTunnel> userTunnelQuery = new QueryWrapper<>();
        userTunnelQuery.eq("tunnel_id", tunnelId);
        long userTunnelCount = userTunnelService.count(userTunnelQuery);
        
        if (userTunnelCount > 0) {
            String errorMsg = String.format(ERROR_USER_PERMISSIONS_IN_USE, userTunnelCount);
            return R.err(errorMsg);
        }
        
        return R.ok();
    }

    /**
     * 获取用户可访问的隧道列表
     * 
     * @param userInfo 用户信息
     * @return 隧道列表
     */
    private List<Tunnel> getUserAccessibleTunnels(UserInfo userInfo) {
        if (userInfo.getRoleId() == ADMIN_ROLE_ID) {
            // 管理员：获取所有启用状态的隧道
            return getActiveTunnels();
        } else {
            // 普通用户：根据权限获取启用状态的隧道
            return getUserAuthorizedTunnels(userInfo.getUserId());
        }
    }

    /**
     * 获取所有启用状态的隧道
     * 
     * @return 启用状态的隧道列表
     */
    private List<Tunnel> getActiveTunnels() {
        return this.list(new QueryWrapper<Tunnel>().eq("status", TUNNEL_STATUS_ACTIVE));
    }

    /**
     * 获取用户有权限的启用隧道
     * 
     * @param userId 用户ID
     * @return 用户有权限的隧道列表
     */
    private List<Tunnel> getUserAuthorizedTunnels(Integer userId) {
        List<UserTunnel> userTunnels = userTunnelMapper.selectList(
            new QueryWrapper<UserTunnel>().eq("user_id", userId)
        );
        
        if (userTunnels.isEmpty()) {
            return java.util.Collections.emptyList(); // 返回空列表
        }
        
        List<Integer> tunnelIds = userTunnels.stream()
                .map(UserTunnel::getTunnelId)
                .collect(Collectors.toList());
                
        return this.list(new QueryWrapper<Tunnel>()
                .in("id", tunnelIds)
                .and(wrapper -> wrapper.isNull("owner_user_id").or().eq("owner_user_id", userId))
                .eq("status", TUNNEL_STATUS_ACTIVE));
    }

    /**
     * 将隧道实体列表转换为DTO列表
     * 
     * @param tunnelEntities 隧道实体列表
     * @return 隧道DTO列表
     */
    private List<TunnelListDto> convertToTunnelListDtos(List<Tunnel> tunnelEntities) {
        return tunnelEntities.stream()
                .map(this::convertToTunnelListDto)
                .collect(Collectors.toList());
    }

    /**
     * 将Tunnel实体转换为TunnelListDto
     * 
     * @param tunnel 隧道实体
     * @return 隧道列表DTO
     */
    private TunnelListDto convertToTunnelListDto(Tunnel tunnel) {
        TunnelListDto dto = new TunnelListDto();
        dto.setId(tunnel.getId().intValue());
        dto.setName(tunnel.getName());
        dto.setIp(tunnel.getInIp());
        dto.setOriginalIp(tunnel.getInIp());
        dto.setEntryAddressMode(TunnelEntryDomainService.ENTRY_ADDRESS_MODE_NONE);
        dto.setType(tunnel.getType());
        dto.setProtocol(tunnel.getProtocol());
        
        // 获取入口节点的端口范围信息
        if (tunnel.getInNodeId() != null) {
            Node inNode = nodeService.getById(tunnel.getInNodeId());
            if (inNode != null) {
                dto.setInNodePortSta(inNode.getPortSta());
                dto.setInNodePortEnd(inNode.getPortEnd());
            }
        }
        
        return dto;
    }

    /**
     * Normal users receive only the address assigned to their own permission.
     * Administrators keep the raw tunnel address in this endpoint so they do
     * not accidentally see one user's private allocation while managing all
     * forwards.
     */
    private void applyUserEntryAddresses(List<TunnelListDto> tunnelDtos, Integer userId) {
        if (tunnelDtos.isEmpty()) {
            return;
        }
        Map<Integer, UserIngressAddressService.Address> addresses = userIngressAddressService.forUser(userId);
        tunnelDtos.removeIf(tunnel -> !addresses.containsKey(tunnel.getId()));
        for (TunnelListDto tunnelDto : tunnelDtos) {
            UserIngressAddressService.Address address = addresses.get(tunnelDto.getId());
            tunnelDto.setOriginalIp(null);
            tunnelDto.setEntryAddressMode(address.mode());
            tunnelDto.setEntryDomainId(address.domainId());
            tunnelDto.setEntryDomain(address.domain());
            tunnelDto.setIp(address.address());
        }
    }

    /**
     * 隧道诊断功能
     * 
     * @param tunnelId 隧道ID
     * @return 诊断结果响应
     */
    @Override
    public R diagnoseTunnel(Long tunnelId) {
        // 1. 验证隧道是否存在
        Tunnel tunnel = this.getById(tunnelId);
        if (tunnel == null) {
            return R.err(ERROR_TUNNEL_NOT_FOUND);
        }

        // 2. 获取入口和出口节点信息
        Node inNode = nodeService.getById(tunnel.getInNodeId());
        if (inNode == null) {
            return R.err(ERROR_IN_NODE_NOT_FOUND);
        }

        Node outNode = null;
        if (tunnel.getType() == TUNNEL_TYPE_TUNNEL_FORWARD) {
            outNode = nodeService.getById(tunnel.getOutNodeId());
            if (outNode == null) {
                return R.err(ERROR_OUT_NODE_NOT_FOUND);
            }
        }

        List<DiagnosisResult> results = new ArrayList<>();

        // 3. 根据隧道类型执行不同的诊断策略
        if (tunnel.getType() == TUNNEL_TYPE_PORT_FORWARD) {
            // 端口转发：只给入口节点发送诊断指令，TCP ping谷歌443端口
            DiagnosisResult inResult = performTcpPingDiagnosisWithConnectionCheck(inNode, "www.google.com", 443, "入口->外网");
            results.add(inResult);
        } else {
            // 隧道转发：入口TCP ping出口，出口TCP ping谷歌443端口
            int outNodePort = getOutNodeTcpPort(tunnel.getId());
            DiagnosisResult inToOutResult = performTcpPingDiagnosisWithConnectionCheck(inNode, outNode.getServerIp(), outNodePort, "入口->出口");
            results.add(inToOutResult);

            // 先检查出口节点的真实连接状态，然后再进行诊断
            DiagnosisResult outToExternalResult = performTcpPingDiagnosisWithConnectionCheck(outNode, "www.google.com", 443, "出口->外网");
            results.add(outToExternalResult);
        }

        // 4. 构建诊断报告
        Map<String, Object> diagnosisReport = new HashMap<>();
        diagnosisReport.put("tunnelId", tunnelId);
        diagnosisReport.put("tunnelName", tunnel.getName());
        diagnosisReport.put("tunnelType", tunnel.getType() == TUNNEL_TYPE_PORT_FORWARD ? "端口转发" : "隧道转发");
        diagnosisReport.put("results", results);
        diagnosisReport.put("timestamp", System.currentTimeMillis());

        return R.ok(diagnosisReport);
    }

    /**
     * Starts a bounded asynchronous scan. The HTTP response is immediate;
     * progress and results are read through the task endpoint instead of
     * holding a browser/API request open longer than its timeout.
     */
    @Override
    public R diagnoseTunnelForwards(Long tunnelId) {
        Tunnel tunnel = this.getById(tunnelId);
        if (tunnel == null) {
            return R.err(ERROR_TUNNEL_NOT_FOUND);
        }

        UserInfo currentUser = getCurrentUserInfo();
        QueryWrapper<Forward> forwardQuery = new QueryWrapper<Forward>()
                .eq("tunnel_id", tunnelId)
                .orderByAsc("inx")
                .orderByAsc("id");
        if (!Objects.equals(currentUser.getRoleId(), ADMIN_ROLE_ID)) {
            if (tunnel.getOwnerUserId() != null
                    && !Objects.equals(tunnel.getOwnerUserId(), currentUser.getUserId().longValue())) {
                return R.err(403, "没有检测此隧道的权限");
            }
            UserTunnel assignment = userTunnelMapper.selectOne(new QueryWrapper<UserTunnel>()
                    .eq("user_id", currentUser.getUserId())
                    .eq("tunnel_id", tunnelId));
            if (assignment == null) {
                return R.err(403, "没有检测此隧道的权限");
            }
            forwardQuery.eq("user_id", currentUser.getUserId());
        }

        List<Forward> forwards = forwardService.list(forwardQuery);
        return diagnosisView(tunnelForwardDiagnosisTaskService.start(tunnel, currentUser.getUserId(), forwards));
    }

    @Override
    public R getTunnelForwardDiagnosisTask(String taskId) {
        UserInfo currentUser = getCurrentUserInfo();
        return diagnosisView(tunnelForwardDiagnosisTaskService.get(taskId, currentUser.getUserId(),
                Objects.equals(currentUser.getRoleId(), ADMIN_ROLE_ID)));
    }

    @Override
    public R cancelTunnelForwardDiagnosisTask(String taskId) {
        UserInfo currentUser = getCurrentUserInfo();
        return diagnosisView(tunnelForwardDiagnosisTaskService.cancel(taskId, currentUser.getUserId(),
                Objects.equals(currentUser.getRoleId(), ADMIN_ROLE_ID)));
    }

    private R diagnosisView(R result) {
        if (isAdministrator() || result == null || result.getCode() != 0 || !(result.getData() instanceof Map<?, ?> data)) return result;
        Object tunnelId = data.get("tunnelId");
        Tunnel tunnel = tunnelId instanceof Number ? this.getById(((Number) tunnelId).longValue()) : null;
        return tunnel != null && Objects.equals(tunnel.getOwnerUserId(), currentUserId())
                ? result : UserDiagnosisView.restrict(result);
    }

    /**
     * 获取出口节点的TCP端口
     * 通过隧道ID查找转发服务的出口端口，如果没有则使用默认SSH端口22
     * 
     * @param tunnelId 隧道ID
     * @return TCP端口号
     */
    private int getOutNodeTcpPort(Long tunnelId) {
        List<Forward> forwards = forwardService.list(new QueryWrapper<Forward>().eq("tunnel_id", tunnelId).eq("status", TUNNEL_STATUS_ACTIVE));
        if (!forwards.isEmpty()) {
            return forwards.get(0).getOutPort();
        }
        // 如果没有转发服务，使用默认SSH端口22
        return 22;
    }

    /**
     * 执行TCP ping诊断
     * 
     * @param node 执行TCP ping的节点
     * @param targetIp 目标IP地址
     * @param port 目标端口
     * @param description 诊断描述
     * @return 诊断结果
     */
    private DiagnosisResult performTcpPingDiagnosis(Node node, String targetIp, int port, String description) {
        try {
            // 构建TCP ping请求数据
            JSONObject tcpPingData = new JSONObject();
            tcpPingData.put("ip", targetIp);
            tcpPingData.put("port", port);
            tcpPingData.put("count", 4);
            tcpPingData.put("timeout", 5000); // 5秒超时

            // 发送TCP ping命令到节点
            GostDto gostResult = WebSocketServer.send_msg(node.getId(), tcpPingData, "TcpPing");
            
            DiagnosisResult result = new DiagnosisResult();
            result.setNodeId(node.getId());
            result.setNodeName(node.getName());
            result.setTargetIp(targetIp);
            result.setTargetPort(port);
            result.setDescription(description);
            result.setTimestamp(System.currentTimeMillis());

            TcpPingDiagnosisParser.Result parsed = TcpPingDiagnosisParser.parse(gostResult);
            result.setSuccess(parsed.success());
            result.setMessage(parsed.message());
            result.setAverageTime(parsed.averageTime());
            result.setPacketLoss(parsed.packetLoss());

            return result;
        } catch (Exception e) {
            DiagnosisResult result = new DiagnosisResult();
            result.setNodeId(node.getId());
            result.setNodeName(node.getName());
            result.setTargetIp(targetIp);
            result.setTargetPort(port);
            result.setDescription(description);
            result.setSuccess(false);
            result.setMessage("诊断执行异常: " + e.getMessage());
            result.setTimestamp(System.currentTimeMillis());
            result.setAverageTime(-1.0);
            result.setPacketLoss(100.0);
            return result;
        }
    }

    /**
     * 执行TCP ping诊断（带连接状态检查）
     * 
     * @param node 执行TCP ping的节点
     * @param targetIp 目标IP地址
     * @param port 目标端口
     * @param description 诊断描述
     * @return 诊断结果
     */
    private DiagnosisResult performTcpPingDiagnosisWithConnectionCheck(Node node, String targetIp, int port, String description) {
        DiagnosisResult result = new DiagnosisResult();
        result.setNodeId(node.getId());
        result.setNodeName(node.getName());
        result.setTargetIp(targetIp);
        result.setTargetPort(port);
        result.setDescription(description);
        result.setTimestamp(System.currentTimeMillis());

        try {
            return performTcpPingDiagnosis(node, targetIp, port, description);
        } catch (Exception e) {
            result.setSuccess(false);
            result.setMessage("连接检查异常: " + e.getMessage());
            result.setAverageTime(-1.0);
            result.setPacketLoss(100.0);
            return result;
        }
    }


    // ========== 内部数据类 ==========

    /**
     * 用户信息封装类
     */
    @Data
    private static class UserInfo {
        private final Integer userId;
        private final Integer roleId;
    }

    /**
     * 节点验证结果封装类
     */
    @Data
    private static class NodeValidationResult {
        private final boolean hasError;
        private final String errorMessage;
        private final Node node;

        private NodeValidationResult(boolean hasError, String errorMessage, Node node) {
            this.hasError = hasError;
            this.errorMessage = errorMessage;
            this.node = node;
        }

        public static NodeValidationResult success(Node node) {
            return new NodeValidationResult(false, null, node);
        }

        public static NodeValidationResult error(String errorMessage) {
            return new NodeValidationResult(true, errorMessage, null);
        }
    }

    /**
     * 诊断结果数据类
     */
    @Data
    public static class DiagnosisResult {
        private Long nodeId;
        private String nodeName;
        private String targetIp;
        private Integer targetPort;
        private String description;
        private boolean success;
        private String message;
        private double averageTime;
        private double packetLoss;
        private long timestamp;
    }
}
