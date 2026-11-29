package com.admin.common.task;

import com.admin.common.service.UserTunnelAliasService;
import com.admin.common.dto.GostDto;
import com.admin.common.utils.GostUtil;
import com.admin.common.utils.WebSocketServer;
import com.admin.common.utils.TunnelIngressNodeResolver;
import com.admin.common.service.UserProtocolPolicyService;
import com.admin.entity.User;
import com.admin.mapper.ForwardSyncTaskMapper;
import com.admin.service.ForwardService;
import com.admin.service.TunnelService;
import com.admin.service.UserService;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.admin.entity.Forward;
import com.admin.entity.ForwardSyncTask;
import com.admin.entity.Tunnel;
import com.admin.entity.UserTunnel;
import com.admin.service.UserTunnelService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class ForwardSyncTaskServiceTest {
    @Test void onlineIngressUpdatesImmediatelyAndReconnectOnlyReceivesTheLatestDestination() {
        ForwardSyncTaskService service = new ForwardSyncTaskService();
        var mapper = mock(ForwardSyncTaskMapper.class);
        var executor = mock(ForwardSyncTaskExecutor.class);
        var forwards = mock(ForwardService.class);
        var tunnels = mock(TunnelService.class);
        var users = mock(UserService.class);
        var resolver = mock(TunnelIngressNodeResolver.class);
        ReflectionTestUtils.setField(service, "forwardSyncTaskMapper", mapper);
        ReflectionTestUtils.setField(service, "forwardSyncTaskExecutor", executor);
        ReflectionTestUtils.setField(service, "forwardService", forwards);
        ReflectionTestUtils.setField(service, "tunnelService", tunnels);
        ReflectionTestUtils.setField(service, "userService", users);
        ReflectionTestUtils.setField(service, "ingressNodeResolver", resolver);
        var grants = mock(UserTunnelService.class);
        ReflectionTestUtils.setField(service, "userTunnelService", grants);
        ReflectionTestUtils.setField(service, "userProtocolPolicyService", mock(UserProtocolPolicyService.class));

        Forward forward = new Forward();
        forward.setId(12L);
        forward.setUserId(3);
        forward.setTunnelId(42);
        forward.setStatus(1);
        forward.setInPort(16000);
        forward.setStrategy("fifo");
        forward.setInterfaceName("eth0");
        forward.setProxyProtocol(0);
        var grant = new UserTunnel();
        grant.setId(8);
        grant.setSpeedId(17);
        when(grants.getOne(any(), eq(false))).thenReturn(grant);
        when(forwards.getById(12L)).thenReturn(forward);
        Tunnel tunnel = new Tunnel();
        tunnel.setType(1);
        tunnel.setStatus(1);
        tunnel.setTcpListenAddr("");
        tunnel.setUdpListenAddr("");
        when(tunnels.getById(42)).thenReturn(tunnel);
        when(resolver.isIngressNode(eq(tunnel), anyLong())).thenReturn(true);
        User owner = new User();
        owner.setStatus(1);
        owner.setRoleId(0);
        when(users.getById(3)).thenReturn(owner);
        when(forwards.update(isNull(), any())).thenReturn(true);

        var rows = new ConcurrentHashMap<Long, ForwardSyncTask>();
        var sequence = new AtomicLong();
        var rejoined = new AtomicBoolean();
        List<String> reconnectCommands = new ArrayList<>();
        when(mapper.insert(any(ForwardSyncTask.class))).thenAnswer(call -> {
            ForwardSyncTask task = call.getArgument(0);
            task.setId(sequence.incrementAndGet());
            rows.put(task.getId(), task);
            return 1;
        });
        when(mapper.deleteRetargetForForward(12L)).thenAnswer(call -> {
            int count = rows.size();
            rows.clear();
            return count;
        });
        when(mapper.deleteByOperationId(anyString())).thenAnswer(call -> {
            rows.values().removeIf(task -> task.getOperationId().equals(call.getArgument(0)));
            return 1;
        });
        when(mapper.selectByOperationId(anyString())).thenAnswer(call -> rows.values().stream()
                .filter(task -> task.getOperationId().equals(call.getArgument(0))).toList());
        when(mapper.selectById(anyLong())).thenAnswer(call -> rows.get(call.<Long>getArgument(0)));
        when(mapper.claim(anyLong(), anyLong())).thenAnswer(call -> {
            ForwardSyncTask task = rows.get(call.<Long>getArgument(0));
            task.setTaskStatus("running");
            return 1;
        });
        when(mapper.markSucceeded(anyLong(), anyLong())).thenAnswer(call -> {
            rows.get(call.<Long>getArgument(0)).setTaskStatus("succeeded");
            return 1;
        });
        when(mapper.makeReadyForNode(eq(1L), anyLong())).thenAnswer(call -> {
            rows.values().stream().filter(task -> task.getNodeId() == 1L)
                    .forEach(task -> task.setNextRetryTime(call.<Long>getArgument(1)));
            return 1;
        });
        when(mapper.selectReadyForNode(eq(1L), anyLong(), anyInt())).thenAnswer(call -> rows.values().stream()
                .filter(task -> task.getNodeId() == 1L && task.getNextRetryTime() <= call.<Long>getArgument(1)).toList());
        doAnswer(call -> {
            service.executeClaimedTask(call.getArgument(0));
            return null;
        }).when(executor).execute(anyLong());
        doAnswer(call -> {
            service.dispatchReadyForOperation(call.getArgument(0));
            return null;
        }).when(executor).dispatchOperation(anyString());
        var ingress = new LinkedHashSet<>(List.of(1L, 2L)); // offline ingress is first
        var ok = new GostDto();
        ok.setMsg("OK");
        String first = "192.0.2.20:443";
        String latest = "192.0.2.30:443";
        try (var sockets = mockStatic(WebSocketServer.class)) {
            sockets.when(() -> WebSocketServer.nodeConnectionIdentity(1L)).thenAnswer(call -> rejoined.get() ? "rejoined" : null);
            sockets.when(() -> WebSocketServer.nodeConnectionIdentity(2L)).thenReturn("online");
            sockets.when(() -> WebSocketServer.send_msg(anyLong(), any(), eq("UpdateService"))).thenAnswer(call -> {
                if (call.<Long>getArgument(0) == 1L) reconnectCommands.add(call.getArgument(1).toString());
                return ok;
            });

            forward.setRemoteAddr(first);
            assertEquals(0, service.retarget(forward, first, ingress, "12_3_8").getCode());
            sockets.verify(() -> WebSocketServer.send_msg(eq(2L), any(), eq("UpdateService")));
            sockets.verify(() -> WebSocketServer.send_msg(eq(1L), any(), anyString()), never());
            assertEquals(Long.MAX_VALUE, rows.values().stream().filter(t -> t.getNodeId() == 1L).findFirst().orElseThrow().getNextRetryTime());

            forward.setRemoteAddr(latest);
            assertEquals(0, service.retarget(forward, latest, ingress, "12_3_8").getCode());
            assertEquals(2, rows.size(), "retain only the current destination per ingress");
            service.executeClaimedTask(1L);
            sockets.verify(() -> WebSocketServer.send_msg(eq(1L), any(), anyString()), never());

            rejoined.set(true);
            service.retryPendingForNode(1L);
            assertEquals(1, reconnectCommands.size());
            String configuration = reconnectCommands.getFirst();
            assertTrue(configuration.contains(latest) && !configuration.contains(first));
            JSONArray services = JSONArray.parseArray(configuration);
            for (Object serviceConfig : services) {
                JSONObject endpoint = (JSONObject) serviceConfig;
                assertEquals(":16000", endpoint.getString("addr"));
                assertEquals("eth0", endpoint.getJSONObject("metadata").getString("interface"));
                assertEquals("17", endpoint.getString("limiter"));
            }
            assertTrue(rows.isEmpty(), "completed operations leave no pending tasks");
        }
    }

    @Test void bindConflictsRetryPromptlyWithoutAcceleratingOtherFailures() {
        ForwardSyncTaskService service = new ForwardSyncTaskService();
        ForwardSyncTask task = new ForwardSyncTask(); task.setAttempts(12);
        assertEquals(Long.valueOf(31_000L), ReflectionTestUtils.invokeMethod(service,
                "nextRetryTime", task, 1_000L, "listen tcp: address already in use"));
        assertEquals(Long.valueOf(301_000L), ReflectionTestUtils.invokeMethod(service,
                "nextRetryTime", task, 1_000L, "node offline"));
        task.setAttempts(0);
        assertEquals(Long.valueOf(6_000L), ReflectionTestUtils.invokeMethod(service,
                "nextRetryTime", task, 1_000L, "address already in use"));
    }
    @Test void resumingOnALegacyAgentStopsBeforeLegacyCleanupOrResume() {
        ForwardSyncTaskService service = new ForwardSyncTaskService();
        UserTunnelAliasService aliases = mock(UserTunnelAliasService.class);
        ReflectionTestUtils.setField(service, "userTunnelAliasService", aliases);
        Forward forward = new Forward(); forward.setProxyProtocol(2);
        ForwardSyncTask task = new ForwardSyncTask(); task.setNodeId(5L); task.setOperation("resume");
        GostDto denied = new GostDto(); denied.setMsg("请升级节点后端");
        try (var commands = mockStatic(GostUtil.class)) {
            commands.when(() -> GostUtil.CheckForwardProxyProtocolSupport(5L, 2)).thenReturn(denied);
            String error = ReflectionTestUtils.invokeMethod(service, "executeIngress", task, forward, new Tunnel());
            assertNotNull(error); assertTrue(error.contains("升级节点后端"));
            verifyNoInteractions(aliases);
            commands.verify(() -> GostUtil.ResumeService(anyLong(), anyString()), never());
            commands.verify(() -> GostUtil.UpdateChains(anyLong(), anyString(), anyString(), anyString(), any()), never());
        }
    }
    @ParameterizedTest @ValueSource(ints = {1, 2})
    void resumingOnARevisionOneAgentStopsBeforeAnyCleanupResumeOrChainUpdate(int version) {
        ForwardSyncTaskService service = new ForwardSyncTaskService();
        UserTunnelAliasService aliases = mock(UserTunnelAliasService.class);
        ReflectionTestUtils.setField(service, "userTunnelAliasService", aliases);
        Forward forward = new Forward(); forward.setProxyProtocol(version);
        ForwardSyncTask task = new ForwardSyncTask(); task.setNodeId(5L); task.setOperation("resume");
        GostDto revisionOne = new GostDto(); revisionOne.setMsg("OK");
        revisionOne.setData(JSONObject.of("forwardProxyProtocol", 1, "proxyProtocolVersions", JSONArray.of(1, 2)));
        try (var socket = mockStatic(WebSocketServer.class)) {
            socket.when(() -> WebSocketServer.send_msg(eq(5L), any(), eq("ForwardProxyProtocolCapabilities")))
                    .thenReturn(revisionOne);
            String error = ReflectionTestUtils.invokeMethod(service, "executeIngress", task, forward, new Tunnel());
            assertNotNull(error); assertTrue(error.contains("升级节点后端"));
            verifyNoInteractions(aliases);
            socket.verify(() -> WebSocketServer.send_msg(anyLong(), any(),
                    argThat(command -> !"ForwardProxyProtocolCapabilities".equals(command))), never());
        }
    }

    @Test void aPreUpgradeTaskPausesBothItsOldNameAndTheCurrentCanonicalName() {
        ForwardSyncTaskService service = new ForwardSyncTaskService();
        UserTunnelService grants = mock(UserTunnelService.class);
        UserTunnelAliasService aliases = mock(UserTunnelAliasService.class);
        ReflectionTestUtils.setField(service, "userTunnelService", grants);
        ReflectionTestUtils.setField(service, "userTunnelAliasService", aliases);
        Forward forward = new Forward(); forward.setId(12L); forward.setUserId(3); forward.setTunnelId(42);
        UserTunnel grant = new UserTunnel(); grant.setId(9);
        when(grants.getOne(any(), eq(false))).thenReturn(grant);
        when(aliases.legacyNames(forward, grant)).thenReturn(List.of("12_3_8"));
        ForwardSyncTask task = new ForwardSyncTask(); task.setNodeId(5L); task.setOperation("pause"); task.setServiceName("12_3_8");
        GostDto ok = new GostDto(); ok.setMsg("OK");
        try (var commands = mockStatic(GostUtil.class)) {
            commands.when(() -> GostUtil.PauseService(5L, "12_3_8")).thenReturn(ok);
            commands.when(() -> GostUtil.PauseService(5L, "12_3_9")).thenReturn(ok);
            String error = ReflectionTestUtils.invokeMethod(service, "executeIngress", task, forward, new Tunnel());
            assertNull(error);
            commands.verify(() -> GostUtil.PauseService(5L, "12_3_8"));
            commands.verify(() -> GostUtil.PauseService(5L, "12_3_9"));
            assertEquals("12_3_8", task.getServiceName());
        }
    }
}
