package com.admin.service.impl;

import com.admin.common.dto.UserTunnelDto;
import com.admin.common.dto.UserTunnelUpdateDto;
import com.admin.common.constants.AccountAccess;
import com.admin.common.task.ForwardPauseTaskService;
import com.admin.common.lang.R;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.UserMapper;
import com.admin.service.TunnelEntryDomainService;
import com.admin.service.TunnelService;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class UserTunnelServiceImplTest {
    @Test void legacyLimitsAreIgnoredWhenEditingAnExistingGrant() {
        UserTunnelServiceImpl service = spy(new UserTunnelServiceImpl());
        UserMapper users = mock(UserMapper.class);
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service,"forwardPauseTaskService",mock(ForwardPauseTaskService.class));
        User owner = new User(); owner.setRoleId(1); when(users.lockById(7L)).thenReturn(owner);
        UserTunnel grant = new UserTunnel(); grant.setId(9); grant.setUserId(7); grant.setTunnelId(42);
        grant.setTlsPolicy("UNRESTRICTED"); grant.setAllowUdp(true); grant.setInFlow(12345L); grant.setOutFlow(6789L);
        doReturn(grant).when(service).getById(9);
        doAnswer(call -> {
            UpdateWrapper<UserTunnel> update = call.getArgument(1);
            String sql = update.getSqlSet(); String filter = update.getSqlSegment();
            assertFalse(sql.contains("in_flow")); assertFalse(sql.contains("out_flow"));
            assertTrue(sql.startsWith("status="));
            assertFalse(sql.contains("tls_policy"));
            assertFalse(sql.contains("speed_id"));
            assertTrue(filter.contains("id")); assertTrue(update.getParamNameValuePairs().containsValue(9));
            assertFalse(update.getParamNameValuePairs().containsValue("TLS_ONLY")); return true;
        }).when(service).update(isNull(),any());
        UserTunnelUpdateDto edit = new UserTunnelUpdateDto(); edit.setId(9); edit.setFlow(100L); edit.setNum(10);
        edit.setTlsPolicy("TLS_ONLY"); edit.setAllowUdp(false); edit.setStatus(1);
        assertEquals(0,service.updateUserTunnel(edit).getCode());
        assertEquals("UNRESTRICTED", grant.getTlsPolicy()); assertTrue(grant.getAllowUdp());
        assertEquals(12345L,grant.getInFlow()); assertEquals(6789L,grant.getOutFlow());
    }

    @Test void aGrantOnlyNeedsTheUserAndTunnel() {
        UserTunnelServiceImpl service = spy(new UserTunnelServiceImpl());
        UserMapper users = mock(UserMapper.class);
        when(users.lockById(7L)).thenReturn(new User());
        ReflectionTestUtils.setField(service, "userMapper", users);
        TunnelService tunnels = mock(TunnelService.class);
        when(tunnels.getById(42)).thenReturn(new Tunnel());
        ReflectionTestUtils.setField(service, "tunnelService", tunnels);
        TunnelEntryDomainService domains = mock(TunnelEntryDomainService.class);
        when(domains.validateUserEntryAssignment(42, "NONE", null)).thenReturn(R.ok());
        ReflectionTestUtils.setField(service, "tunnelEntryDomainService", domains);
        doReturn(null).when(service).getOne(any());
        doAnswer(call -> {
            UserTunnel grant = call.getArgument(0);
            assertEquals(AccountAccess.NO_EXPIRY, grant.getExpTime());
            assertEquals(AccountAccess.NO_TRAFFIC_LIMIT_GB, grant.getFlow());
            assertEquals(AccountAccess.NO_FORWARD_LIMIT, grant.getNum());
            assertEquals("UNRESTRICTED", grant.getTlsPolicy());
            assertTrue(grant.getAllowUdp());
            assertNull(grant.getSpeedId());
            return true;
        }).when(service).save(any());
        UserTunnelDto assignment = new UserTunnelDto();
        assignment.setUserId(7);
        assignment.setTunnelId(42);
        assertEquals(0, service.assignUserTunnel(assignment).getCode());
    }

    @Test
    void privateTunnelCannotBeAssignedToAnotherUser() {
        TunnelService tunnelService = mock(TunnelService.class);
        UserTunnelServiceImpl service = new UserTunnelServiceImpl();
        ReflectionTestUtils.setField(service, "tunnelService", tunnelService);
        UserMapper users = mock(UserMapper.class);
        when(users.lockById(8L)).thenReturn(new User());
        ReflectionTestUtils.setField(service, "userMapper", users);

        Tunnel tunnel = new Tunnel();
        tunnel.setOwnerUserId(7L);
        when(tunnelService.getById(42)).thenReturn(tunnel);

        UserTunnelDto assignment = new UserTunnelDto();
        assignment.setTunnelId(42);
        assignment.setUserId(8);
        R result = service.assignUserTunnel(assignment);

        assertEquals(403, result.getCode());
        assertEquals("用户自建隧道不能授权给其他用户", result.getMsg());
    }
}
