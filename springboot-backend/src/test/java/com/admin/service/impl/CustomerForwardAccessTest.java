package com.admin.service.impl;

import com.admin.common.constants.AccountAccess;
import com.admin.common.constants.ForwardStatus;
import com.admin.common.dto.ForwardDto;
import com.admin.common.dto.ForwardUpdateDto;
import com.admin.common.dto.NodeDto;
import com.admin.common.dto.TunnelDto;
import com.admin.common.dto.VpsHostDto;
import com.admin.common.lang.R;
import com.admin.common.service.ForwardCreationService;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.Forward;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.TunnelEntryNodeMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.NodeService;
import com.admin.service.TunnelService;
import com.admin.service.UserTunnelService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CustomerForwardAccessTest {
    @Test void selfRegisteredAccountCannotCreateInfrastructureOrUseAnAccidentallyAssignedVps() {
        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(JwtUtil::getRoleIdFromToken).thenReturn(AccountAccess.SELF_REGISTERED_ROLE_ID);
            assertEquals(403, new NodeServiceImpl().createNode(new NodeDto()).getCode());
            assertEquals(403, new TunnelServiceImpl().createTunnel(new TunnelDto()).getCode());

            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "buyer-session");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                jwt.when(() -> JwtUtil.getRoleIdFromToken("buyer-session")).thenReturn(AccountAccess.SELF_REGISTERED_ROLE_ID);
                jwt.when(() -> JwtUtil.getUserIdFromToken("buyer-session")).thenReturn(7L);
                VpsHostServiceImpl vps = new VpsHostServiceImpl();
                UserMapper users = mock(UserMapper.class);
                ReflectionTestUtils.setField(vps, "userMapper", users);
                User buyer = new User(); buyer.setRoleId(AccountAccess.SELF_REGISTERED_ROLE_ID); buyer.setStatus(1);
                when(users.selectById(7L)).thenReturn(buyer);
                assertEquals(403, vps.createHost(new VpsHostDto()).getCode());
                assertTrue(vps.listAccessibleHosts(7L, false).isEmpty());
                assertNull(vps.findOperableHost(7L, false, 45L));
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        }
    }

    @Test void buyerCreateChecksTargetsBeforeAnyRuleLookupAndLegacyAccountKeepsHostnames() {
        ForwardServiceImpl service = new ForwardServiceImpl();
        ForwardCreationService queued = mock(ForwardCreationService.class);
        ReflectionTestUtils.setField(service, "forwardCreationService", queued);
        ForwardDto create = new ForwardDto();
        create.setTunnelId(42);
        create.setRemoteAddr("tracking.example:443");
        when(queued.findExisting(7, null, null)).thenReturn(R.ok());
        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(JwtUtil::getUserIdFromToken).thenReturn(7);
            jwt.when(JwtUtil::getNameFromToken).thenReturn("buyer");
            jwt.when(JwtUtil::getRoleIdFromToken).thenReturn(AccountAccess.SELF_REGISTERED_ROLE_ID);
            assertNotEquals(0, service.createForward(create).getCode());
            create.setRemoteAddr("1.1.1.1:443");
            create.setVpsHostId(45L);
            assertEquals(403, service.createForward(create).getCode());
            verifyNoInteractions(queued);

            create.setVpsHostId(null);
            create.setRemoteAddr(" 1.1.1.1:443, [2606:4700::1]:443 ");
            assertEquals(0, service.createForward(create).getCode());
            assertEquals("1.1.1.1:443,[2606:4700::1]:443", create.getRemoteAddr());

            jwt.when(JwtUtil::getRoleIdFromToken).thenReturn(1);
            create.setRemoteAddr("tracking.example:443");
            assertEquals(0, service.createForward(create).getCode());
            assertEquals("tracking.example:443", create.getRemoteAddr());
        }
    }

    @Test void administratorEditingACustomerRuleStillEnforcesTheLockedOwnerPolicy() {
        ForwardServiceImpl service = spy(new ForwardServiceImpl());
        UserMapper users = mock(UserMapper.class);
        ForwardMapper forwards = mock(ForwardMapper.class);
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "baseMapper", forwards);

        Forward forward = new Forward(); forward.setId(15L); forward.setUserId(7); forward.setStatus(1);
        doReturn(forward).when(service).getById(15L);
        when(forwards.selectOne(any())).thenReturn(forward);
        User buyer = new User(); buyer.setId(7L); buyer.setStatus(1); buyer.setRoleId(AccountAccess.SELF_REGISTERED_ROLE_ID);
        when(users.lockById(7L)).thenReturn(buyer);

        ForwardUpdateDto update = new ForwardUpdateDto();
        update.setId(15L); update.setTunnelId(42); update.setRemoteAddr("tracking.example:443");
        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(JwtUtil::getUserIdFromToken).thenReturn(1);
            jwt.when(JwtUtil::getRoleIdFromToken).thenReturn(0);
            jwt.when(JwtUtil::getNameFromToken).thenReturn("admin");
            R rejected = service.updateForward(update);
            assertNotEquals(0, rejected.getCode());
            assertTrue(rejected.getMsg().contains("公网 IP"));
            verify(users).lockById(7L);
        }
    }

    @Test void editsCannotUndoAPauseOrAnInProgressLifecycleAction() {
        ForwardServiceImpl service = spy(new ForwardServiceImpl());
        UserMapper users = mock(UserMapper.class);
        ForwardMapper forwards = mock(ForwardMapper.class);
        ForwardCreationService writes = mock(ForwardCreationService.class);
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "baseMapper", forwards);
        ReflectionTestUtils.setField(service, "forwardCreationService", writes);

        Forward forward = new Forward();
        forward.setId(15L);
        forward.setUserId(7);
        forward.setStatus(ForwardStatus.PAUSED);
        doReturn(forward).when(service).getById(15L);
        when(forwards.selectOne(any())).thenReturn(forward);
        User owner = new User();
        owner.setStatus(1);
        when(users.lockById(7L)).thenReturn(owner);

        ForwardUpdateDto update = new ForwardUpdateDto();
        update.setId(15L);
        update.setTunnelId(42);
        update.setRemoteAddr("192.0.2.10:443");
        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(JwtUtil::getUserIdFromToken).thenReturn(1);
            jwt.when(JwtUtil::getRoleIdFromToken).thenReturn(0);
            jwt.when(JwtUtil::getNameFromToken).thenReturn("admin");
            assertEquals("该转发已暂停，请先恢复后再编辑", service.updateForward(update).getMsg());
            forward.setStatus(ForwardStatus.SYNCING);
            assertEquals("转发正在与节点同步，请等待当前操作完成", service.updateForward(update).getMsg());
            verifyNoInteractions(writes);
        }
    }

    @Test void editReturnsTheReasonWhenTheRequestedPortIsOutsideTheIngressRange() {
        ForwardServiceImpl service = spy(new ForwardServiceImpl());
        UserMapper users = mock(UserMapper.class);
        ForwardMapper forwards = mock(ForwardMapper.class);
        TunnelService tunnels = mock(TunnelService.class);
        ForwardCreationService writes = mock(ForwardCreationService.class);
        ReflectionTestUtils.setField(service, "userMapper", users);
        ReflectionTestUtils.setField(service, "baseMapper", forwards);
        ReflectionTestUtils.setField(service, "tunnelService", tunnels);
        ReflectionTestUtils.setField(service, "forwardCreationService", writes);
        service.userTunnelService = mock(UserTunnelService.class);
        service.tunnelEntryNodeMapper = mock(TunnelEntryNodeMapper.class);
        service.nodeService = mock(NodeService.class);

        Forward forward = new Forward(); forward.setId(15L); forward.setUserId(1); forward.setStatus(1);
        forward.setInPort(20001); forward.setTunnelId(42);
        doReturn(forward).when(service).getById(15L);
        when(forwards.selectOne(any())).thenReturn(forward);
        User owner = new User(); owner.setId(1L); owner.setStatus(1); owner.setRoleId(0);
        when(users.lockById(1L)).thenReturn(owner);
        Tunnel tunnel = new Tunnel(); tunnel.setId(42L); tunnel.setStatus(1); tunnel.setType(1); tunnel.setInNodeId(9L);
        when(tunnels.getById(42)).thenReturn(tunnel);
        Node node = new Node(); node.setId(9L); node.setPortSta(20000); node.setPortEnd(30000);
        when(service.nodeService.getNodeById(9L)).thenReturn(node);
        ForwardUpdateDto update = new ForwardUpdateDto(); update.setId(15L); update.setTunnelId(42);
        update.setInPort(10443); update.setRemoteAddr("192.0.2.10:443");

        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(JwtUtil::getUserIdFromToken).thenReturn(1);
            jwt.when(JwtUtil::getRoleIdFromToken).thenReturn(0);
            jwt.when(JwtUtil::getNameFromToken).thenReturn("admin");
            R result = service.updateForward(update);
            assertNotEquals(0, result.getCode());
            assertEquals("指定的入口端口 10443 已被占用或不在允许范围内", result.getMsg());
            verifyNoInteractions(writes);
        }
    }
}
