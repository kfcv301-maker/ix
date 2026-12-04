package com.admin.controller;

import com.admin.common.aop.RoleAspect;
import com.admin.common.constants.ForwardStatus;
import com.admin.common.dto.GostDto;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.Node;
import com.admin.service.ForwardService;
import com.admin.service.NodeService;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class NodeOutboundRoutesControllerTest {
    private static final String PATH = "/api/v1/node/outbound-routes";
    private final NodeOutboundRoutesController controller = new NodeOutboundRoutesController();

    NodeOutboundRoutesControllerTest() {
        controller.nodeService = mock(NodeService.class);
        controller.forwardService = mock(ForwardService.class);
    }

    @Test
    void aRegularUserCannotReadNodeRoutes() throws Exception {
        var factory = new AspectJProxyFactory(controller);
        factory.addAspect(new RoleAspect());
        var mvc = MockMvcBuilders.standaloneSetup((NodeOutboundRoutesController) factory.getProxy()).build();
        try (var jwt = mockStatic(JwtUtil.class)) {
            jwt.when(() -> JwtUtil.getRoleIdFromToken("fixture-user")).thenReturn(1);
            mvc.perform(post(PATH).header("Authorization", "fixture-user")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":26}"))
                    .andExpect(jsonPath("$.code").value(403));
            verifyNoInteractions(controller.nodeService, controller.forwardService);
        }
    }

    @Test
    void oldAgentReportsUnsupportedAndNewAgentReturnsBoundedRouteData() throws Exception {
        when(controller.nodeService.getById(26L)).thenReturn(new Node());
        var savedForward = new Forward();
        savedForward.setId(123L);
        savedForward.setName("本地测试规则");
        savedForward.setStatus(1);
        when(controller.forwardService.listByIds(List.of(123L))).thenReturn(List.of(savedForward));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        var legacy = new GostDto();
        legacy.setResponseType("UnknownCommandResponse");
        var current = new GostDto();
        current.setResponseType("GetOutboundRoutesResponse");
        current.setMsg("OK");
        current.setData(JSONObject.parseObject("""
                {"version":1,"routes":[{"service":"123_5_34_tls","protocol":"tcp","position":1,
                 "address":"[2001:db8::1]:443","strategy":"rand","uploadBytes":"18446744073709551615",
                 "downloadBytes":"0","active":3,"lastDial":1760000000000}]}
                """));
        try (var socket = mockStatic(WebSocketServer.class)) {
            socket.when(() -> WebSocketServer.nodeConnectionIdentity(26L)).thenReturn("fixture-session");
            socket.when(() -> WebSocketServer.send_msg(26L, Map.of("offset", 0), "GetOutboundRoutes"))
                    .thenReturn(legacy, current);
            mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":26}"))
                    .andExpect(jsonPath("$.msg").value("当前节点版本未提供出站统计，升级节点程序后可查看"));
            mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":26}"))
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.routes[0].editable").value(true))
                    .andExpect(jsonPath("$.data.routes[0].paused").value(false))
                    .andExpect(jsonPath("$.data.routes[0].forwardName").value("本地测试规则"))
                    .andExpect(jsonPath("$.data.routes[0].uploadBytes").value("18446744073709551615"))
                    .andExpect(jsonPath("$.data.routes[0].health").doesNotExist());
            savedForward.setStatus(ForwardStatus.PAUSED);
            mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":26}"))
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.routes[0].paused").value(true))
                    .andExpect(jsonPath("$.data.routes[0].editable").value(false));
        }
    }

    @Test
    void exposesVerifiedTcpProbeDetailsAndRejectsInconsistentEligibility() throws Exception {
        when(controller.nodeService.getById(26L)).thenReturn(new Node());
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var report = new GostDto();
        report.setResponseType("GetOutboundRoutesResponse");
        report.setMsg("OK");
        var payload = JSONObject.parseObject("""
                {"version":1,"routes":[{"service":"123_5_34_tcp","protocol":"tcp","position":1,
                 "address":"192.0.2.1:443","strategy":"fifo","uploadBytes":"0","downloadBytes":"0",
                 "active":0,"lastDial":0,"health":{"state":"unhealthy","eligible":false,
                 "checkedAt":1760000000000,"failures":3,"successes":0,"failureThreshold":3,
                 "recoveryThreshold":2,"intervalSeconds":10,"timeoutSeconds":3}}]}
                """);
        report.setData(payload);
        try (var socket = mockStatic(WebSocketServer.class)) {
            socket.when(() -> WebSocketServer.nodeConnectionIdentity(26L)).thenReturn("fixture-session");
            socket.when(() -> WebSocketServer.send_msg(26L, Map.of("offset", 0), "GetOutboundRoutes")).thenReturn(report);
            mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":26}"))
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.routes[0].health.state").value("unhealthy"))
                    .andExpect(jsonPath("$.data.routes[0].health.eligible").value(false))
                    .andExpect(jsonPath("$.data.routes[0].health.failures").value(3));
            payload.getJSONArray("routes").getJSONObject(0).getJSONObject("health").put("eligible", true);
            mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":26}"))
                    .andExpect(jsonPath("$.msg").value("节点返回的出站数据格式无效"));
        }
    }
}
