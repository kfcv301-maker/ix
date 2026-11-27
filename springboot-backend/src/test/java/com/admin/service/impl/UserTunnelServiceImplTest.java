package com.admin.service.impl;

import com.admin.common.dto.UserTunnelDto;
import com.admin.common.dto.UserTunnelUpdateDto;
import com.admin.common.service.UserProtocolPolicyService;
import com.admin.common.task.UserProtocolPolicySyncService;
import com.admin.common.task.ForwardPauseTaskService;
import com.admin.common.lang.R;
import com.admin.entity.Forward;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.NodeDeletionMapper;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserTunnelMapper;
import com.admin.service.ForwardService;
import com.admin.service.UserService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.admin.common.utils.WebSocketServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class UserTunnelServiceImplTest {
    @Test void protocolUpdateOnlyWritesTheSelectedGrantAndPreservesTrafficCounters() {
        UserTunnelServiceImpl service = spy(new UserTunnelServiceImpl());
        UserService users = mock(UserService.class);
        UserProtocolPolicyService policy = new UserProtocolPolicyService();
        UserProtocolPolicySyncService sync = mock(UserProtocolPolicySyncService.class);
        ReflectionTestUtils.setField(policy,"userService",users);
        ReflectionTestUtils.setField(service,"userProtocolPolicyService",policy);
        ReflectionTestUtils.setField(service,"userProtocolPolicySyncService",sync);
        ReflectionTestUtils.setField(service,"forwardPauseTaskService",mock(ForwardPauseTaskService.class));
        User owner = new User(); owner.setRoleId(1); when(users.getById(7)).thenReturn(owner);
        UserTunnel grant = new UserTunnel(); grant.setId(9); grant.setUserId(7); grant.setTunnelId(42);
        grant.setTlsPolicy("UNRESTRICTED"); grant.setAllowUdp(true); grant.setInFlow(12345L); grant.setOutFlow(6789L);
        doReturn(grant).when(service).getById(9);
        doAnswer(call -> {
            UpdateWrapper<UserTunnel> update = call.getArgument(1);
            String sql = update.getSqlSet(); String filter = update.getSqlSegment();
            assertFalse(sql.contains("in_flow")); assertFalse(sql.contains("out_flow"));
            assertTrue(sql.contains("tls_policy")); assertTrue(sql.contains("protocol_sync_generation"));
            assertTrue(filter.contains("id")); assertTrue(update.getParamNameValuePairs().containsValue(9));
            assertTrue(update.getParamNameValuePairs().containsValue("TLS_ONLY")); return true;
        }).when(service).update(isNull(),any());
        UserTunnelUpdateDto edit = new UserTunnelUpdateDto(); edit.setId(9); edit.setFlow(100L); edit.setNum(10);
        edit.setTlsPolicy("TLS_ONLY"); edit.setAllowUdp(false);
        assertEquals(0,service.updateUserTunnel(edit).getCode());
        assertTrue(grant.getProtocolSyncPending()); assertNotNull(grant.getProtocolSyncGeneration());
        assertEquals(12345L,grant.getInFlow()); assertEquals(6789L,grant.getOutFlow());
        verify(sync).syncGrant(9); verifyNoMoreInteractions(sync);
    }

    @Test
    void privateTunnelCannotBeAssignedToAnotherUser() {
        UserMapper users = mock(UserMapper.class);
        NodeDeletionMapper tunnels = mock(NodeDeletionMapper.class);
        UserTunnelServiceImpl service = new UserTunnelServiceImpl();
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "nodeDeletionMapper", tunnels);

        User buyer = new User(); buyer.setId(8L); buyer.setStatus(1);
        Tunnel tunnel = new Tunnel(); tunnel.setOwnerUserId(7L);
        when(users.lockById(8L)).thenReturn(buyer);
        when(tunnels.lockTunnel(42L)).thenReturn(tunnel);

        UserTunnelDto assignment = new UserTunnelDto();
        assignment.setTunnelId(42);
        assignment.setUserId(8);
        R result = service.assignUserTunnel(assignment);

        assertEquals(403, result.getCode());
        assertEquals("用户自建隧道不能授权给其他用户", result.getMsg());
    }
    @Test void assignmentForMissingAccountDoesNotInspectOrModifyTheTunnel() {
        UserMapper users = mock(UserMapper.class);
        NodeDeletionMapper tunnels = mock(NodeDeletionMapper.class);
        UserTunnelServiceImpl service = new UserTunnelServiceImpl();
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "nodeDeletionMapper", tunnels);
        UserTunnelDto assignment = new UserTunnelDto();
        assignment.setTunnelId(42); assignment.setUserId(8);
        assertNotEquals(0, service.assignUserTunnel(assignment).getCode());
        verify(users).lockById(8L);
        verifyNoInteractions(tunnels);
    }

    @Test void revokeUsesACommittedReadAfterTakingTheOwnerAndTunnelLocks() {
        UserMapper users = mock(UserMapper.class);
        NodeDeletionMapper tunnels = mock(NodeDeletionMapper.class);
        UserTunnelMapper grants = mock(UserTunnelMapper.class);
        ForwardService forwards = mock(ForwardService.class);
        UserTunnelServiceImpl service = spy(new UserTunnelServiceImpl());
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "nodeDeletionMapper", tunnels);
        ReflectionTestUtils.setField(service, "baseMapper", grants);
        ReflectionTestUtils.setField(service, "forwardService", forwards);
        UserTunnel grant = new UserTunnel(); grant.setId(9); grant.setUserId(8); grant.setTunnelId(42);
        doReturn(grant).when(service).getById(9);
        when(grants.selectOne(any())).thenAnswer(call -> {
            QueryWrapper<UserTunnel> query = call.getArgument(0);
            assertTrue(query.getSqlSegment().endsWith("FOR UPDATE"));
            return grant;
        });
        when(forwards.getOne(any())).thenAnswer(call -> {
            QueryWrapper<Forward> query = call.getArgument(0);
            assertTrue(query.getSqlSegment().endsWith("LIMIT 1 FOR UPDATE"));
            return new Forward();
        });
        try (var browsers = mockStatic(WebSocketServer.class)) {
            assertNotEquals(0, service.removeUserTunnel(9).getCode());
            var order = inOrder(users, tunnels, grants, forwards);
            order.verify(users).lockById(8L);
            order.verify(tunnels).lockTunnel(42L);
            order.verify(grants).selectOne(any());
            order.verify(forwards).getOne(any());
            verify(service, never()).removeById(9);
            browsers.verifyNoInteractions();
        }
    }

    @Test void revokeInvalidatesBrowserOnlyAfterTheGrantDeletionCommits() {
        UserMapper users = mock(UserMapper.class);
        NodeDeletionMapper tunnels = mock(NodeDeletionMapper.class);
        UserTunnelMapper grants = mock(UserTunnelMapper.class);
        ForwardService forwards = mock(ForwardService.class);
        UserTunnelServiceImpl service = spy(new UserTunnelServiceImpl());
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "nodeDeletionMapper", tunnels);
        ReflectionTestUtils.setField(service, "baseMapper", grants);
        ReflectionTestUtils.setField(service, "forwardService", forwards);
        UserTunnel grant = new UserTunnel(); grant.setId(9); grant.setUserId(8); grant.setTunnelId(42);
        doReturn(grant).when(service).getById(9);
        when(grants.selectOne(any())).thenReturn(grant);
        doReturn(true).when(service).removeById(9);
        try (var browsers = mockStatic(WebSocketServer.class)) {
            TransactionSynchronizationManager.initSynchronization();
            try {
                assertEquals(0, service.removeUserTunnel(9).getCode());
                browsers.verifyNoInteractions();
                TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
                browsers.verify(() -> WebSocketServer.closeUserSessions(8L));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }
}
