package com.admin.common.service;

import com.admin.entity.Forward;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrafficPoolPrivateDnsTest {
    static final String POOL="12345678-1234-4123-8123-123456789abc";
    static final String PROFILE="12345678-1234-4123-8123-123456789def";
    final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    final TrafficPoolService pools=mock(TrafficPoolService.class);
    final NodeMapper nodes=mock(NodeMapper.class);
    final TunnelMapper tunnels=mock(TunnelMapper.class);
    final TrafficPoolObserver observer=mock(TrafficPoolObserver.class);
    final TrafficPoolPrivateDns publisher=new TrafficPoolPrivateDns(jdbc,mock(PlatformTransactionManager.class),
            pools,nodes,tunnels,observer,mock(AirportConnectionService.class),POOL+";38;pool.example.com;"+PROFILE+";10801,10802");

    @AfterEach void close() { publisher.close(); }

    void boundPool() {
        var pool=new TrafficPoolState();pool.id=POOL;pool.tunnelIds=List.of(38L);
        var tunnel=new Tunnel();tunnel.setId(38L);tunnel.setStatus(1);
        when(pools.load(POOL,false)).thenReturn(pool);
        when(tunnels.selectById(38L)).thenReturn(tunnel);
        when(jdbc.queryForObject(anyString(),eq(Integer.class),eq(38L),eq(POOL))).thenReturn(1);
        when(pools.tunnelEntries(tunnel)).thenReturn(Set.of(11L,12L,13L));
    }

    static Forward rule(long id,int port) {
        var rule=new Forward();rule.setId(id);rule.setTunnelId(38);rule.setInPort(port);rule.setUpdatedTime(100L);return rule;
    }

    static Node node(long id) {
        var node=new Node();node.setId(id);node.setStatus(1);return node;
    }

    static TrafficPoolState.Member member(long id) {
        var member=new TrafficPoolState.Member();member.nodeId=id;return member;
    }

    @Test void waitsWhenOneRequiredRuleIsPausedOrMissing() {
        boundPool();
        when(pools.activeRules(any())).thenReturn(List.of(rule(3,10801)));
        assertFalse(publisher.inputs().rulesActive());
        verifyNoInteractions(nodes,observer);
    }

    @Test void onlyIncludesBoundMembersWithCurrentInventoryAndEveryPortReachable() {
        boundPool();
        when(pools.activeRules(any())).thenReturn(List.of(rule(3,10801),rule(4,10802)));
        when(pools.members(POOL)).thenReturn(List.of(member(11),member(12),member(13),member(14)));
        var one=node(11);var two=node(12);var three=node(13);
        when(nodes.selectBatchIds(List.of(11L,12L,13L))).thenReturn(List.of(one,two,three));
        when(observer.reported(anyLong(),anyLong())).thenReturn(true);
        when(pools.ruleStatus(anyList(),eq(11L),anyLong())).thenReturn(new TrafficPoolService.RuleStatus(150L,2,2,2));
        when(pools.ruleStatus(anyList(),eq(12L),anyLong())).thenReturn(new TrafficPoolService.RuleStatus(150L,2,2,2));
        when(pools.ruleStatus(anyList(),eq(13L),anyLong())).thenReturn(new TrafficPoolService.RuleStatus(99L,2,2,2));
        when(observer.addresses(one)).thenReturn(List.of("1.1.1.1"));
        when(observer.addresses(two)).thenReturn(List.of("8.8.8.8"));
        var ok=new TrafficPoolObserver.Probe(true,3L,"reachable");
        var failed=new TrafficPoolObserver.Probe(false,null,"timeout");
        when(observer.probeAll(anyCollection(),eq(10801))).thenReturn(Map.of("1.1.1.1",ok,"8.8.8.8",ok));
        when(observer.probeAll(anyCollection(),eq(10802))).thenReturn(Map.of("1.1.1.1",ok,"8.8.8.8",failed));
        var inputs=publisher.inputs();
        assertEquals(Map.of(11L,"1.1.1.1",12L,"8.8.8.8"),inputs.verifiedInventory());
        assertEquals(List.of("1.1.1.1"),publisher.probe(inputs));
    }
}
