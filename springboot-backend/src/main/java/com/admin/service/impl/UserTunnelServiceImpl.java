package com.admin.service.impl;

import com.admin.common.constants.AccountAccess;
import com.admin.common.dto.UserTunnelDto;
import com.admin.common.dto.UserTunnelQueryDto;
import com.admin.common.dto.UserTunnelUpdateDto;
import com.admin.common.dto.UserTunnelWithDetailDto;
import com.admin.common.lang.R;
import com.admin.common.task.ForwardPauseTaskService;
import com.admin.entity.UserTunnel;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserTunnelMapper;
import com.admin.service.TunnelService;
import com.admin.service.UserTunnelService;
import com.admin.service.ForwardService;
import com.admin.service.TunnelEntryDomainService;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.Tunnel;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Locale;

/**
 * <p>
 * 用户隧道权限服务实现类
 * 提供用户隧道权限的分配、查询、更新和删除功能
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Service
public class UserTunnelServiceImpl extends ServiceImpl<UserTunnelMapper, UserTunnel> implements UserTunnelService {
    @Resource private UserMapper userMapper;

    // ========== 常量定义 ==========
    
    /** 成功响应消息 */
    private static final String SUCCESS_ASSIGN_MSG = "用户隧道权限分配成功";
    private static final String SUCCESS_REMOVE_MSG = "用户隧道权限删除成功";
    private static final String SUCCESS_UPDATE_MSG = "用户隧道权限更新成功";
    
    /** 错误响应消息 */
    private static final String ERROR_ASSIGN_FAILED = "用户隧道权限分配失败";
    private static final String ERROR_PERMISSION_EXISTS = "该用户已拥有此隧道权限";
    private static final String ERROR_PERMISSION_NOT_FOUND = "未找到对应的用户隧道权限记录";
    private static final String ERROR_USER_TUNNEL_NOT_EXISTS = "用户隧道权限不存在";
    private static final String ERROR_UPDATE_FAILED = "用户隧道权限更新失败";

    // ========== 依赖注入 ==========
    
    @Autowired
    @Lazy
    private ForwardService forwardService;
    
    @Autowired
    @Lazy
    private TunnelService tunnelService;
    
    @Autowired
    private TunnelEntryDomainService tunnelEntryDomainService;

    // The worker itself resolves UserTunnelService while processing a task.
    // Lazy injection keeps that graph acyclic at application startup.
    @Autowired
    @Lazy
    private ForwardPauseTaskService forwardPauseTaskService;

    // ========== 公共接口实现 ==========

    /**
     * 分配用户隧道权限
     * 检查权限是否已存在，避免重复分配
     * 
     * @param userTunnelDto 用户隧道权限分配数据传输对象
     * @return 分配结果响应
     */
    @Override
    @Transactional
    public R assignUserTunnel(UserTunnelDto userTunnelDto) {
        if (userMapper.lockById(userTunnelDto.getUserId().longValue()) == null) {
            return R.err("用户不存在");
        }
        Tunnel tunnel = tunnelService.getById(userTunnelDto.getTunnelId());
        if (tunnel == null) return R.err("隧道不存在");
        if (tunnel.getOwnerUserId() != null
                && !tunnel.getOwnerUserId().equals(userTunnelDto.getUserId().longValue())) {
            return R.err(403, "用户自建隧道不能授权给其他用户");
        }
        // 1. 检查权限是否已存在
        if (isUserTunnelPermissionExists(userTunnelDto.getUserId(), userTunnelDto.getTunnelId())) {
            return R.err(ERROR_PERMISSION_EXISTS);
        }
        
        // 2. 创建用户隧道权限实体并验证其可见入口地址。
        UserTunnel userTunnel = buildUserTunnelEntity(userTunnelDto);
        R entryAddressResult = applyEntryAddressAssignment(
                userTunnel,
                userTunnelDto.getTunnelId(),
                userTunnelDto.getEntryAddressMode(),
                userTunnelDto.getEntryDomainId());
        if (entryAddressResult.getCode() != 0) {
            return entryAddressResult;
        }
        // 设置默认状态为启用
        userTunnel.setStatus(1);
        boolean success;
        try {
            success = this.save(userTunnel);
        } catch (DuplicateKeyException exception) {
            return R.err(ERROR_PERMISSION_EXISTS);
        }

        if (success) {
            closeSessionsAfterCommit(userTunnel.getUserId().longValue());
            return R.ok(SUCCESS_ASSIGN_MSG);
        }
        
        return R.err(ERROR_ASSIGN_FAILED);
    }

    /**
     * 获取用户隧道权限列表
     * 通过连表查询获取用户隧道权限及隧道详细信息
     * 
     * @param queryDto 用户隧道权限查询数据传输对象
     * @return 用户隧道权限详情列表响应
     */
    @Override
    public R getUserTunnelList(UserTunnelQueryDto queryDto) {
        List<UserTunnelWithDetailDto> userTunnelDetails = getUserTunnelDetailsFromDatabase(queryDto.getUserId());
        return R.ok(userTunnelDetails);
    }

    /**
     * 删除用户隧道权限
     * 
     * @param id 用户隧道权限ID
     * @return 删除结果响应
     */
    @Override
    @Transactional
    public R removeUserTunnel(Integer id) {
        // 1. 获取用户隧道权限信息
        UserTunnel userTunnel = this.getById(id);
        if (userTunnel == null) {
            return R.err(ERROR_PERMISSION_NOT_FOUND);
        }
        if (userMapper.lockById(userTunnel.getUserId().longValue()) == null) {
            return R.err(ERROR_PERMISSION_NOT_FOUND);
        }

        // Do not let a permission deletion fall back to direct database
        // removal of forwards. Each forward must first enter the durable
        // per-node delete workflow and remain visible until every Agent ACKs.
        long forwardCount = forwardService.count(new QueryWrapper<Forward>()
                .eq("user_id", userTunnel.getUserId()).eq("tunnel_id", userTunnel.getTunnelId()));
        if (forwardCount > 0) {
            return R.err("该权限下仍有 " + forwardCount + " 条转发，请先在转发管理中删除并等待节点清理完成");
        }

        // 删除用户隧道权限记录
        boolean success = this.removeById(id);
        if (success) {
            closeSessionsAfterCommit(userTunnel.getUserId().longValue());
            return R.ok(SUCCESS_REMOVE_MSG);
        }
        return R.err(ERROR_PERMISSION_NOT_FOUND);
    }


    /**
     * 更新用户隧道权限
     * 
     * @param updateDto 用户隧道权限更新数据传输对象
     * @return 更新结果响应
     */
    @Override
    @Transactional
    public R updateUserTunnel(UserTunnelUpdateDto updateDto) {
        // 1. 验证用户隧道权限是否存在
        UserTunnel existingUserTunnel = this.getById(updateDto.getId());
        if (existingUserTunnel == null) {
            return R.err(ERROR_USER_TUNNEL_NOT_EXISTS);
        }
        if (userMapper.lockById(existingUserTunnel.getUserId().longValue()) == null) {
            return R.err(ERROR_USER_TUNNEL_NOT_EXISTS);
        }

        // Older API clients may omit these two fields; in that case retain
        // their existing entry selection instead of silently changing it.
        boolean changeEntry = StringUtils.isNotBlank(updateDto.getEntryAddressMode());
        if (changeEntry) {
            R entryAddressResult = applyEntryAddressAssignment(
                    existingUserTunnel,
                    existingUserTunnel.getTunnelId(),
                    updateDto.getEntryAddressMode(),
                    updateDto.getEntryDomainId());
            if (entryAddressResult.getCode() != 0) {
                return entryAddressResult;
            }
        }
        
        // Update only access fields so concurrent node reports keep their counters.
        UpdateWrapper<UserTunnel> update = new UpdateWrapper<>();
        update.eq("id", existingUserTunnel.getId()).set("status", updateDto.getStatus());
        if (changeEntry) {
            update.set("entry_address_mode", existingUserTunnel.getEntryAddressMode())
                  .set("entry_domain_id", existingUserTunnel.getEntryDomainId());
        }
        boolean success = this.update(null, update);
        
        if (success) {
            closeSessionsAfterCommit(existingUserTunnel.getUserId().longValue());
            if (Integer.valueOf(0).equals(updateDto.getStatus())) {
                forwardPauseTaskService.enqueueForCurrentLimits(existingUserTunnel.getUserId().longValue(),
                        existingUserTunnel.getId().longValue());
            }
            
            return R.ok(SUCCESS_UPDATE_MSG);
        }
        
        return R.err(ERROR_UPDATE_FAILED);
    }

    // ========== 私有辅助方法 ==========

    private void closeSessionsAfterCommit(Long userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            WebSocketServer.closeUserSessions(userId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { WebSocketServer.closeUserSessions(userId); }
        });
    }

    /**
     * 检查用户隧道权限是否已存在
     * 
     * @param userId 用户ID
     * @param tunnelId 隧道ID
     * @return 权限是否已存在
     */
    private boolean isUserTunnelPermissionExists(Integer userId, Integer tunnelId) {
        QueryWrapper<UserTunnel> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("user_id", userId).eq("tunnel_id", tunnelId);
        UserTunnel existingUserTunnel = this.getOne(queryWrapper);
        return existingUserTunnel != null;
    }

    /**
     * 构建用户隧道权限实体对象
     * 
     * @param userTunnelDto 用户隧道权限DTO
     * @return 构建完成的用户隧道权限对象
     */
    private UserTunnel buildUserTunnelEntity(UserTunnelDto userTunnelDto) {
        UserTunnel userTunnel = new UserTunnel();
        userTunnel.setUserId(userTunnelDto.getUserId());
        userTunnel.setTunnelId(userTunnelDto.getTunnelId());
        userTunnel.setExpTime(AccountAccess.NO_EXPIRY);
        userTunnel.setFlow(AccountAccess.NO_TRAFFIC_LIMIT_GB);
        userTunnel.setNum(AccountAccess.NO_FORWARD_LIMIT);
        userTunnel.setFlowResetTime(AccountAccess.NO_FLOW_RESET);
        userTunnel.setTlsPolicy(com.admin.common.service.UserProtocolPolicyService.UNRESTRICTED);
        userTunnel.setAllowUdp(true);
        return userTunnel;
    }

    /**
     * Normalizes the three allowed display choices and verifies that a custom
     * or default domain belongs to the selected tunnel before persisting it.
     */
    private R applyEntryAddressAssignment(UserTunnel userTunnel, Integer tunnelId,
                                          String requestedMode, Long requestedDomainId) {
        String mode = StringUtils.isBlank(requestedMode)
                ? TunnelEntryDomainService.ENTRY_ADDRESS_MODE_NONE
                : requestedMode.trim().toUpperCase(Locale.ROOT);
        R validation = tunnelEntryDomainService.validateUserEntryAssignment(tunnelId, mode, requestedDomainId);
        if (validation.getCode() != 0) {
            return validation;
        }
        userTunnel.setEntryAddressMode(mode);
        userTunnel.setEntryDomainId(TunnelEntryDomainService.ENTRY_ADDRESS_MODE_CUSTOM.equals(mode)
                ? requestedDomainId : null);
        return R.ok();
    }

    /**
     * 从数据库获取用户隧道权限详情
     * 
     * @param userId 用户ID
     * @return 用户隧道权限详情列表
     */
    private List<UserTunnelWithDetailDto> getUserTunnelDetailsFromDatabase(Integer userId) {
        return this.baseMapper.getUserTunnelWithDetails(userId);
    }
}
