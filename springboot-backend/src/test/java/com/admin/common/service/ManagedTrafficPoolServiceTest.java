package com.admin.common.service;

import com.admin.common.migration.TrafficPoolMigration;
import com.admin.common.utils.TunnelIngressNodeResolver;
import com.admin.entity.Forward;
import com.admin.controller.TrafficPoolEnrollmentController;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.VpsHost;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.NodeService;
import com.admin.service.VpsSshService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ManagedTrafficPoolServiceTest {
    private static final String DOMAIN = "pool.example.com";
    private static final String TOKEN = "isolated_test_token_1234567890";
    private static final String ORIGIN = "https://panel.example.com";
    private static final String PIN = "SHA256:" + "a".repeat(43);

    private final Map<Long,Node> registered = new ConcurrentHashMap<>();
    private final Map<Long,Tunnel> createdTunnels = new ConcurrentHashMap<>();
    private final ForwardMapper forwards = mock(ForwardMapper.class);
    private final TrafficPoolObserver observer = mock(TrafficPoolObserver.class);
    private final VpsSshService ssh = mock(VpsSshService.class);
    private final TrafficPoolDns dns = mock(TrafficPoolDns.class, CALLS_REAL_METHODS);
    private final List<TrafficPoolDns.Record> records = new ArrayList<>();
    private JdbcTemplate jdbc;
    private TrafficPoolService pools;
    private ManagedTrafficPoolService managed;
    private TrafficPoolEnrollmentService enrollment;
    private long time;

    @BeforeEach void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE node(id BIGINT PRIMARY KEY,server_ip VARCHAR(45),ip VARCHAR(45),ddns_enabled INT,ddns_record_name VARCHAR(255),updated_time BIGINT)");
        jdbc.execute("CREATE TABLE tunnel(id BIGINT PRIMARY KEY,in_ip VARCHAR(255),in_node_id BIGINT,out_node_id BIGINT,out_ip VARCHAR(255),updated_time BIGINT)");
        jdbc.execute("CREATE TABLE tunnel_entry_node(id BIGINT AUTO_INCREMENT PRIMARY KEY,tunnel_id BIGINT,node_id BIGINT,created_time BIGINT,status INT)");
        new TrafficPoolMigration(jdbc).migrate();
        var tx = new DataSourceTransactionManager(ds);
        NodeMapper nodes = mock(NodeMapper.class);
        TunnelMapper tunnels = mock(TunnelMapper.class);
        UserMapper users = mock(UserMapper.class);
        var admin = new User();
        admin.setId(1L); admin.setRoleId(0); admin.setStatus(1);
        when(users.selectById(1L)).thenReturn(admin);
        var ids = new AtomicLong(10);
        when(nodes.insert(any(Node.class))).thenAnswer(invocation -> {
            Node node = invocation.getArgument(0);
            node.setId(ids.incrementAndGet());
            registered.put(node.getId(),node);
            return jdbc.update("INSERT INTO node(id,server_ip,ip,ddns_enabled) VALUES(?,?,?,0)",
                    node.getId(),node.getServerIp(),node.getIp());
        });
        when(nodes.selectById(anyLong())).thenAnswer(invocation -> registered.get(invocation.getArgument(0)));
        var tunnelIds = new AtomicLong(20);
        when(tunnels.insert(any(Tunnel.class))).thenAnswer(invocation -> {
            Tunnel tunnel = invocation.getArgument(0);
            long id = tunnelIds.incrementAndGet();
            tunnel.setId(id);
            createdTunnels.put(id,tunnel);
            return jdbc.update("INSERT INTO tunnel(id,in_ip) VALUES(?,?)",id,tunnel.getInIp());
        });
        when(tunnels.selectById(anyLong())).thenAnswer(invocation -> createdTunnels.get(invocation.getArgument(0)));
        TunnelIngressNodeResolver ingress = mock(TunnelIngressNodeResolver.class);
        when(ingress.resolveNodeIds(any(Tunnel.class))).thenAnswer(invocation -> {
            Tunnel tunnel = invocation.getArgument(0);
            return new HashSet<>(jdbc.queryForList("SELECT node_id FROM tunnel_entry_node WHERE tunnel_id=?",Long.class,tunnel.getId()));
        });
        when(forwards.selectList(any())).thenReturn(List.of());
        when(observer.addresses(any(Node.class))).thenAnswer(invocation -> List.of(((Node)invocation.getArgument(0)).getServerIp()));
        when(observer.probeAll(anyCollection(),anyInt())).thenAnswer(invocation -> {
            java.util.Collection<String> ips = invocation.getArgument(0);
            return ips.stream().collect(java.util.stream.Collectors.toMap(ip -> ip,ip -> new TrafficPoolObserver.Probe(true,3L,"reachable")));
        });
        doReturn("a".repeat(32)).when(dns).findZone(anyString(),anyString());
        doAnswer(invocation -> List.copyOf(records)).when(dns).list(anyString(),anyString(),anyString());
        doAnswer(invocation -> {
            var record = new TrafficPoolDns.Record("b".repeat(32),"A",invocation.getArgument(1),
                    invocation.getArgument(2),invocation.getArgument(4),false);
            records.add(record);
            return record;
        }).when(dns).create(anyString(),anyString(),anyString(),anyInt(),anyString(),anyString());
        doAnswer(invocation -> { records.remove(invocation.getArgument(1,TrafficPoolDns.Record.class)); return null; })
                .when(dns).delete(anyString(),any(),anyString(),anyString(),anyString());
        when(ssh.check(any(),anyString())).thenReturn(new VpsSshService.HealthCheckResult(true,"",0,PIN,false));
        when(ssh.runPoolAgentScript(any(),anyString(),anyString(),anyInt())).thenAnswer(invocation -> {
            assertEquals(PIN,invocation.getArgument(0,VpsHost.class).getSshFingerprint());
            return 0;
        });
        var agents = mock(NodeService.class);
        when(agents.poolAgentInstaller(any(),eq(ORIGIN))).thenReturn("echo reviewed-installer");
        var groups = new NodeGroupService(jdbc,users,nodes,tx);
        pools = spy(new TrafficPoolService(jdbc,groups,nodes,tunnels,forwards,
                mock(ForwardPortReservationService.class),ingress,dns,observer,tx,"test-key"));
        time = System.currentTimeMillis();
        pools.startedAt = time - 150_000;
        managed = new ManagedTrafficPoolService(jdbc,groups,pools,dns,nodes,tunnels,agents,ssh,tx,mock(TrafficPoolQuota.class));
        enrollment = new TrafficPoolEnrollmentService(jdbc,nodes,groups,pools,managed,tx);
    }

    @AfterEach void close() {
        managed.shutdown();
        pools.close();
        jdbc.execute("DROP ALL OBJECTS");
    }

    @Test void samePoolCommandEnrollsMultipleMachinesAndLeavesNewAddressesUnpublished() throws Exception {
        var pool = managed.configure(1L, new ManagedTrafficPoolService.PoolSettings("",0,"自动接入",DOMAIN,"",TOKEN,null));
        assertThrows(SecurityException.class, () -> enrollment.settings(2L, pool.id()));
        assertTrue(enrollment.settings(1L, pool.id()).command().isEmpty());

        String replacement = "#!/bin/bash\necho fixture";
        var setup = enrollment.save(1L, new TrafficPoolEnrollmentService.Settings(pool.id(), pool.revision(), ORIGIN, replacement, false));
        String key = installKey(setup);
        assertEquals(replacement, enrollment.settings(1L, pool.id()).replacementScript());
        assertFalse(jdbc.queryForObject("SELECT payload FROM traffic_pool WHERE id=?", String.class, pool.id()).contains(key));
        assertFalse(jdbc.queryForObject("SELECT payload FROM traffic_pool WHERE id=?", String.class, pool.id()).contains(replacement));
        assertThrows(SecurityException.class, () -> enrollment.claim(pool.id(), "x".repeat(43), "a".repeat(64), "8.8.8.8"));

        var first = enrollment.claim(pool.id(), key, "a".repeat(64), "8.8.8.8");
        assertTrue(first.contains("reviewed-installer"));
        assertFalse(first.contains(replacement));
        assertEquals(first, enrollment.claim(pool.id(), key, "a".repeat(64), "8.8.8.8"));
        var second = enrollment.claim(pool.id(), key, "b".repeat(64), "1.1.1.1");
        assertNotEquals(first, second);
        assertThrows(IllegalArgumentException.class, () -> enrollment.claim(pool.id(), key, "c".repeat(64), "8.8.8.8"));
        assertThrows(IllegalArgumentException.class, () -> enrollment.claim(pool.id(), key, "a".repeat(64), "8.8.4.4"));

        var attached = managed.detail(1L, pool.id());
        assertEquals(2, attached.servers().size());
        assertEquals(Long.valueOf(21), attached.pool().tunnelId());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tunnel_entry_node", Integer.class));
        assertTrue(attached.servers().stream().allMatch(server -> server.port() == null));
        assertTrue(TrafficPoolDns.desired(pools.members(pool.id())).isEmpty());
        verifyNoInteractions(ssh);

        var updated = enrollment.save(1L, new TrafficPoolEnrollmentService.Settings(pool.id(), setup.revision(),
                "https://alternate.example.com", "echo new fixture", false));
        assertEquals(setup.command(), updated.command());
        var rotated = enrollment.save(1L, new TrafficPoolEnrollmentService.Settings(pool.id(), updated.revision(), ORIGIN, null, true));
        assertNotEquals(setup.command(), rotated.command());
        assertThrows(SecurityException.class, () -> enrollment.claim(pool.id(), key, "b".repeat(64), "1.1.1.1"));
        assertEquals(second, enrollment.claim(pool.id(), installKey(rotated), "b".repeat(64), "1.1.1.1"));
    }

    @Test void bootstrapTrustsOnlyThePeerHeaderInstalledByTheProxy() throws Exception {
        var pool = managed.configure(1L, new ManagedTrafficPoolService.PoolSettings("",0,"代理接入",DOMAIN,"",TOKEN,null));
        var setup = enrollment.save(1L, new TrafficPoolEnrollmentService.Settings(pool.id(), pool.revision(), ORIGIN, null, false));
        String credential = "Bearer " + installKey(setup);
        String proxyKey = "a".repeat(64);
        var controller = new TrafficPoolEnrollmentController(enrollment, proxyKey);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String claim = "/api/v1/traffic-pool/bootstrap/claim/" + pool.id();
        mvc.perform(post(claim).header("Authorization", credential)
                .header("X-Pool-Host-Key", "7".repeat(64)).header("X-Lunaris-Pool-Peer", "8.8.8.8"))
                .andExpect(status().isConflict());
        mvc.perform(post(claim).header("Authorization", credential)
                .header("X-Pool-Host-Key", "7".repeat(64)).header("X-Lunaris-Pool-Peer", "192.168.1.2")
                .header("X-Lunaris-Pool-Proxy",proxyKey)).andExpect(status().isConflict());
        assertTrue(managed.detail(1L,pool.id()).servers().isEmpty());

        mvc.perform(post(claim).header("Authorization", credential)
                .header("X-Pool-Host-Key", "7".repeat(64)).header("X-Lunaris-Pool-Peer", "8.8.8.8")
                .header("X-Lunaris-Pool-Proxy",proxyKey)).andExpect(status().isOk());
        assertEquals("8.8.8.8", managed.detail(1L,pool.id()).servers().getFirst().ip());
    }

    private static String installKey(TrafficPoolEnrollmentService.View setup) {
        var matcher = java.util.regex.Pattern.compile("'([A-Za-z0-9_-]{43})'\\)$").matcher(setup.command());
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    @Test void enrollsWithoutVpsInventoryAndBindsTwoServersToOneTunnel() throws Exception {
        assertThrows(SecurityException.class,() -> managed.enroll(2L,enrollment("8.8.4.4")));
        assertThrows(IllegalArgumentException.class,() -> managed.enroll(1L,enrollment("127.0.0.1")));
        assertEquals(0,managed.get(1L).servers().size());
        managed.enroll(1L,enrollment("8.8.4.4"));
        awaitState(11L,"installed");
        managed.enroll(1L,enrollment("1.1.1.1"));
        awaitState(12L,"installed");
        var view = managed.get(1L);
        assertEquals(21L,view.tunnelId());
        assertEquals(1,createdTunnels.size());
        assertEquals(List.of(11L,12L),jdbc.queryForList("SELECT node_id FROM tunnel_entry_node ORDER BY node_id",Long.class));
        assertEquals(2_500_000_000L,view.servers().getFirst().usedBytes());
        assertEquals(200_000_000_000L,view.servers().getFirst().quotaBytes());
        assertEquals(0,pools.list(1L).size());
        assertThrows(IllegalArgumentException.class,() -> managed.enroll(1L,enrollment("8.8.4.4")));
        verify(ssh,times(2)).runPoolAgentScript(any(),eq("fixture-password"),contains("POOL_IDENTITY"),eq(480));
    }

    @Test void installsThenPublishesOnlyAfterForwardReadinessAndRemovesTheLastOfflineIp() throws Exception {
        managed.save(1L,new ManagedTrafficPoolService.Settings(0,DOMAIN,TOKEN));
        managed.enroll(1L,enrollment("8.8.4.4"));
        awaitState(11L,"installed");
        registered.get(11L).setStatus(1);
        when(observer.reported(eq(11L),anyLong())).thenReturn(true);
        doReturn(true).when(pools).rulesReady(any(TrafficPoolState.class),eq(11L));
        cycle(0); cycle(20_000);
        assertEquals("waiting_rules",managed.get(1L).servers().getFirst().status());
        assertTrue(records.isEmpty());
        var forward = new Forward();
        forward.setId(34L); forward.setInPort(18080);
        when(forwards.selectList(any())).thenReturn(List.of(forward));
        cycle(40_000); cycle(60_000);
        assertEquals(List.of("8.8.4.4"),records.stream().map(TrafficPoolDns.Record::content).toList());
        registered.get(11L).setStatus(0);
        cycle(80_000); cycle(100_000); cycle(120_000);
        assertTrue(records.isEmpty());
        assertEquals("offline",managed.get(1L).servers().getFirst().status());
        assertFalse(jdbc.queryForObject("SELECT payload FROM traffic_pool",String.class).contains(TOKEN));
    }

    @Test void failedInstallCanRetryWithoutAllocatingAnotherNode() throws Exception {
        doReturn(42,0).when(ssh).runPoolAgentScript(any(),anyString(),anyString(),eq(480));
        managed.enroll(1L,enrollment("8.8.4.4"));
        awaitState(11L,"failed");
        assertNull(managed.get(1L).tunnelId());
        managed.enroll(1L,enrollment("8.8.4.4"));
        awaitState(11L,"installed");
        assertEquals(1,registered.size());
        assertEquals(1,managed.get(1L).servers().size());
    }

    @Test void cloudQuotaUsesTheProviderMeterAndAccountsForExtraTraffic() {
        var row=com.alibaba.fastjson2.JSONObject.of("max_traffic","200","extra_traffic_gb",30,
                "used_traffic","190.9","traffic_exhausted",false);
        var quota=TrafficPoolQuota.readQuota(row,1234);
        assertEquals(230_000_000_000L,quota.totalBytes());
        assertEquals(190_900_000_000L,quota.usedBytes());
        assertEquals(39_100_000_000L,quota.remainingBytes());
        assertEquals(1234,quota.syncedAt());
        row.put("traffic_exhausted",true);
        assertEquals(0,TrafficPoolQuota.readQuota(row,1234).remainingBytes());
        row.remove("used_traffic");
        assertNull(TrafficPoolQuota.readQuota(row,1234));
    }

    @Test void createsPoolsThenBatchesAndAppendsOnlyToTheSelectedPool() throws Exception {
        var first=managed.configure(1L,new ManagedTrafficPoolService.PoolSettings("",0,"第一组",DOMAIN,"",TOKEN,null));
        var second=managed.configure(1L,new ManagedTrafficPoolService.PoolSettings("",0,"第二组","other.example.com","",TOKEN,null));
        assertNull(first.tunnelId());
        assertEquals(2,managed.configured(1L).size());
        assertTrue(managed.detail(1L,first.id()).servers().isEmpty());
        var results=managed.enrollBatch(1L,new ManagedTrafficPoolService.Batch(first.id(),
                List.of(enrollment("8.8.4.4"),enrollment("127.0.0.1"),enrollment("8.8.4.4"),enrollment("1.1.1.1"))));
        assertEquals(List.of(true,false,false,true),results.stream().map(ManagedTrafficPoolService.EnrollmentResult::accepted).toList());
        awaitState(11L,"installed"); awaitState(12L,"installed");
        assertEquals(2,managed.detail(1L,first.id()).servers().size());
        assertTrue(managed.detail(1L,second.id()).servers().isEmpty());
        var added=managed.enrollBatch(1L,new ManagedTrafficPoolService.Batch(first.id(),List.of(enrollment("8.8.8.8"))));
        assertTrue(added.getFirst().accepted());
        awaitState(13L,"installed");
        var current=managed.detail(1L,first.id());
        assertEquals(List.of(11L,12L,13L),current.servers().stream().map(ManagedTrafficPoolService.Server::id).toList());
        assertEquals(21L,current.pool().tunnelId());
        assertEquals(1,createdTunnels.size());
        assertFalse(managed.enrollBatch(1L,new ManagedTrafficPoolService.Batch(second.id(),
                List.of(enrollment("8.8.4.4")))).getFirst().accepted());
    }

    @Test void keepsTheNodeAndReconcilesDnsWhenItsBoundAddressChanges() throws Exception {
        var pool=managed.configure(1L,new ManagedTrafficPoolService.PoolSettings("",0,"验证换址",DOMAIN,"",TOKEN,null));
        managed.enrollBatch(1L,new ManagedTrafficPoolService.Batch(pool.id(),List.of(enrollment("8.8.4.4"))));
        awaitState(11L,"installed");
        registered.get(11L).setStatus(1);
        when(observer.reported(eq(11L),anyLong())).thenReturn(true);
        doReturn(true).when(pools).rulesReady(any(TrafficPoolState.class),eq(11L));
        var forward=new Forward();
        forward.setId(34L); forward.setInPort(18080);
        when(forwards.selectList(any())).thenReturn(List.of(forward));
        cycle(pool.id(),0); cycle(pool.id(),20_000);
        assertEquals(List.of("8.8.4.4"),records.stream().map(TrafficPoolDns.Record::content).toList());
        var change=new ManagedTrafficPoolService.AddressChange(pool.id(),11L,"1.1.1.1","root","fixture-password");
        assertThrows(IllegalArgumentException.class,()->managed.changeAddress(1L,change));
        when(observer.probe("1.1.1.1",18080)).thenReturn(true);
        managed.changeAddress(1L,change);
        assertEquals("1.1.1.1",jdbc.queryForObject("SELECT server_ip FROM node WHERE id=11",String.class));
        registered.get(11L).setIp("1.1.1.1");
        registered.get(11L).setServerIp("1.1.1.1");
        var pending = managed.detail(1L,pool.id()).servers().getFirst();
        assertFalse(pending.published());
        assertTrue(pending.previousAddressPublished());
        cycle(pool.id(),40_000); cycle(pool.id(),60_000);
        assertEquals(new HashSet<>(List.of("8.8.4.4","1.1.1.1")),
                new HashSet<>(records.stream().map(TrafficPoolDns.Record::content).toList()));
        cycle(pool.id(),80_000);
        assertEquals(List.of("1.1.1.1"),records.stream().map(TrafficPoolDns.Record::content).toList());
        assertTrue(managed.detail(1L,pool.id()).servers().getFirst().published());
        verify(ssh,times(1)).runPoolAgentScript(any(),anyString(),contains("POOL_IDENTITY"),eq(480));
    }

    @Test void prioritizesKnownLowBalancesAndKeepsRulesThroughTheDrainWindow() throws Exception {
        var quota = mock(TrafficPoolQuota.class);
        org.springframework.test.util.ReflectionTestUtils.setField(pools,"quota",quota);
        var sync = mock(com.admin.common.task.ForwardSyncTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(pools,"syncTasks",sync);
        when(quota.quota("8.8.4.4")).thenReturn(new TrafficPoolQuota.Quota(200,190,10,false,true,time));
        when(quota.quota("1.1.1.1")).thenReturn(new TrafficPoolQuota.Quota(200,10,190,false,true,time));
        var pool=managed.configure(1L,new ManagedTrafficPoolService.PoolSettings("",0,"Priority",DOMAIN,"",TOKEN,null,1));
        managed.enrollBatch(1L,new ManagedTrafficPoolService.Batch(pool.id(),List.of(enrollment("8.8.4.4"),enrollment("1.1.1.1"))));
        awaitState(11L,"installed"); awaitState(12L,"installed");
        registered.get(11L).setStatus(1); registered.get(12L).setStatus(1);
        when(observer.reported(anyLong(),anyLong())).thenReturn(true);
        doReturn(true).when(pools).rulesReady(any(TrafficPoolState.class),anyLong());
        var forward=new Forward();
        forward.setId(34L); forward.setUserId(1); forward.setInPort(18080);
        when(forwards.selectList(any())).thenReturn(List.of(forward));
        cycle(pool.id(),0); cycle(pool.id(),20_000);
        assertEquals(List.of("8.8.4.4"),records.stream().map(TrafficPoolDns.Record::content).toList());

        pools.setRetirement(1L,pool.id(),11L,true);
        var member=pools.members(pool.id()).stream().filter(row->row.nodeId==11L).findFirst().orElseThrow();
        assertEquals(0,member.dnsWithdrawnAt);
        cycle(pool.id(),40_000);
        assertEquals(List.of("1.1.1.1"),records.stream().map(TrafficPoolDns.Record::content).toList());
        long earliest=time+40_000+1_800_000;
        var draining=managed.detail(1L,pool.id()).servers().stream().filter(row->row.id()==11L).findFirst().orElseThrow();
        assertEquals(earliest,draining.earliestRetirementAt());
        assertEquals("draining",draining.status());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM tunnel_entry_node",Integer.class));

        var services=Set.of("34_1_0_tcp","34_1_0_udp");
        doReturn(new TrafficPoolInventory.Snapshot(services,Map.of("34_1_0_tcp",0L,"34_1_0_udp",0L),
                earliest-1,"fixture")).when(pools).retirementInventory(eq(11L),anyLong());
        cycle(pool.id(),1_839_999);
        verifyNoInteractions(sync);

        doReturn(new TrafficPoolInventory.Snapshot(services,Map.of("34_1_0_tcp",1L,"34_1_0_udp",0L),
                earliest+20_000,"fixture")).when(pools).retirementInventory(eq(11L),anyLong());
        cycle(pool.id(),1_860_000);
        verifyNoInteractions(sync);
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM tunnel_entry_node",Integer.class));

        doReturn(new TrafficPoolInventory.Snapshot(services,Map.of("34_1_0_tcp",0L,"34_1_0_udp",0L),
                earliest+40_000,"fixture")).when(pools).retirementInventory(eq(11L),anyLong());
        cycle(pool.id(),1_880_000);
        assertEquals(List.of(12L),jdbc.queryForList("SELECT node_id FROM tunnel_entry_node",Long.class));
        verify(sync).preparePoolIngressCleanup(forward,11L,Set.of("34_1_0"));
        assertEquals("retired",managed.detail(1L,pool.id()).servers().stream()
                .filter(row->row.id()==11L).findFirst().orElseThrow().status());
    }

    private ManagedTrafficPoolService.Enrollment enrollment(String ip) {
        return new ManagedTrafficPoolService.Enrollment(ip,22,"fixture-password",ORIGIN,2_500_000_000L,200_000_000_000L);
    }

    private void cycle(long elapsed) {
        cycle(TrafficPoolService.MANAGED_ID,elapsed);
    }

    private void cycle(String id,long elapsed) {
        pools.clock = Clock.fixed(Instant.ofEpochMilli(time+elapsed),ZoneOffset.UTC);
        pools.process(id);
    }

    private void awaitState(long id,String expected) throws Exception {
        long deadline = System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime()<deadline) {
            if (expected.equals(jdbc.queryForObject("SELECT install_status FROM traffic_pool_host WHERE node_id=?",String.class,id))) return;
            Thread.sleep(20);
        }
        assertEquals(expected,jdbc.queryForObject("SELECT install_status FROM traffic_pool_host WHERE node_id=?",String.class,id));
    }
}
