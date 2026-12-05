package com.admin.common.service;

import com.admin.entity.Forward;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelMapper;
import com.alibaba.fastjson2.JSON;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Publishes a verified IPv4 set for selected forwards on a single bound ingress pool. */
@Service
@DependsOn("trafficPoolMigration")
public class TrafficPoolPrivateDns {
    private static final long PROBE_INTERVAL=20_000;
    private static final int MAX_ADDRESSES=64;

    record Scope(String poolId, long tunnelId, String alias, String connection, Set<Integer> ports) {
        static Scope read(String value) {
            if(value.isBlank()) return null;
            var fields=value.split(";",-1);
            if(fields.length!=5) throw new IllegalArgumentException("Invalid private DNS pool scope");
            var ports=new TreeSet<Integer>();
            for(String item:fields[4].split(",",-1)) {
                int port=Integer.parseInt(item);
                if(port<1 || port>65535 || !ports.add(port)) throw new IllegalArgumentException("Invalid private DNS ports");
            }
            long tunnel=Long.parseLong(fields[1]);
            String alias=TrafficPoolService.domain(fields[2]);
            if(tunnel<1 || ports.isEmpty() || ports.size()>16 || alias.isEmpty()) throw new IllegalArgumentException("Invalid private DNS pool scope");
            return new Scope(AirportConnectionService.uuid(fields[0]),tunnel,alias,AirportConnectionService.uuid(fields[3]),Set.copyOf(ports));
        }
    }

    record Inputs(boolean rulesActive, List<String> ruleGeneration, Map<Long,String> verifiedInventory) { }
    record Snapshot(long revision,List<String> addresses,long acknowledgedAt) { }
    public record Status(String alias,String state,long revision,int addresses,long acknowledgedAt) { }

    private final Scope scope;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TrafficPoolService pools;
    private final NodeMapper nodes;
    private final TunnelMapper tunnels;
    private final TrafficPoolObserver observer;
    private final AirportConnectionService connections;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->{
        Thread thread=new Thread(r,"private-pool-dns");thread.setDaemon(true);return thread;
    });
    private final AtomicBoolean busy=new AtomicBoolean();
    private final Clock clock=Clock.systemUTC();
    private Inputs lastInputs;
    private List<String> verified=List.of();
    private long lastProbe;
    private volatile String state="waiting_rules";

    public TrafficPoolPrivateDns(JdbcTemplate jdbc,PlatformTransactionManager manager,TrafficPoolService pools,
                                 NodeMapper nodes,TunnelMapper tunnels,TrafficPoolObserver observer,
                                 AirportConnectionService connections,@Value("${traffic-pool.private-dns.scope:}") String config) {
        this.scope=Scope.read(config);this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.pools=pools;
        this.nodes=nodes;this.tunnels=tunnels;this.observer=observer;this.connections=connections;
    }

    @PreDestroy void close() { worker.shutdownNow(); }

    public Status status(String poolId) {
        if(scope==null || !scope.poolId().equals(poolId)) return null;
        Snapshot previous=snapshot(false);
        return new Status(scope.alias(),state,previous==null?0:previous.revision(),
                previous==null?0:previous.addresses().size(),previous==null?0:previous.acknowledgedAt());
    }

    @Scheduled(initialDelay=10_000,fixedDelay=5_000,scheduler="trafficPoolScheduler")
    void tick() {
        if(scope==null || !busy.compareAndSet(false,true)) return;
        try {
            worker.execute(()->{
                try { reconcile(); }
                catch(RuntimeException error) { state="retry"; }
                finally { busy.set(false); }
            });
        } catch(RejectedExecutionException stopped) { busy.set(false); }
    }

    Inputs inputs() {
        var pool=pools.load(scope.poolId(),false);
        var tunnel=tunnels.selectById(scope.tunnelId());
        if(tunnel==null || !Objects.equals(tunnel.getStatus(),1) || !pool.tunnelIds.contains(scope.tunnelId())
                || !Objects.equals(1,jdbc.queryForObject("SELECT COUNT(*) FROM traffic_pool_tunnel WHERE tunnel_id=? AND pool_id=?",
                Integer.class,scope.tunnelId(),scope.poolId()))) {
            return new Inputs(false,List.of(),Map.of());
        }
        var rules=pools.activeRules(pool).stream().filter(f->f.getTunnelId()!=null && f.getTunnelId().longValue()==scope.tunnelId()
                && f.getInPort()!=null && scope.ports().contains(f.getInPort())).toList();
        if(rules.size()!=scope.ports().size() || !rules.stream().map(Forward::getInPort).collect(java.util.stream.Collectors.toSet()).equals(scope.ports())) {
            return new Inputs(false,List.of(),Map.of());
        }
        var generation=rules.stream().map(f->f.getId()+":"+f.getInPort()+":"+f.getUpdatedTime()).sorted().toList();
        long changedAt=rules.stream().map(Forward::getUpdatedTime).filter(Objects::nonNull).max(Long::compare).orElse(0L);
        var bindings=pools.tunnelEntries(tunnel);
        var members=pools.members(pool.id).stream().filter(m->m.enabled && bindings.contains(m.nodeId)).toList();
        if(members.isEmpty()) return new Inputs(true,generation,Map.of());
        var ready=new TreeMap<Long,String>();
        long now=clock.millis();
        for(var node:nodes.selectBatchIds(members.stream().map(m->m.nodeId).toList())) {
            if(!Objects.equals(node.getStatus(),1) || !observer.reported(node.getId(),now)) continue;
            var inventory=pools.ruleStatus(rules,node.getId(),now);
            if(inventory.reportedAt()==null || inventory.reportedAt()<changedAt || inventory.tcp()!=rules.size()) continue;
            observer.addresses(node).stream().filter(ip->!ip.contains(":")).findFirst().ifPresent(ip->ready.put(node.getId(),ip));
        }
        return new Inputs(true,generation,Map.copyOf(ready));
    }

    List<String> probe(Inputs candidate) {
        var addresses=new TreeSet<>(candidate.verifiedInventory().values());
        if(addresses.size()>MAX_ADDRESSES) throw new IllegalStateException("Too many private DNS pool members");
        var ready=new TreeSet<>(addresses);
        for(int port:scope.ports()) {
            if(ready.isEmpty()) break;
            var responses=observer.probeAll(ready,port);
            ready.removeIf(ip->responses.get(ip)==null || !responses.get(ip).reachable());
        }
        return List.copyOf(ready);
    }

    private void reconcile() {
        var current=inputs();
        if(!current.rulesActive()) { lastInputs=null;state="waiting_rules";return; }
        long now=clock.millis();
        if(!current.equals(lastInputs) || now-lastProbe>=PROBE_INTERVAL) {
            verified=probe(current);
            if(!current.equals(inputs())) { lastInputs=null;state="checking";return; }
            lastInputs=current;
            lastProbe=clock.millis();
        }
        if(verified.isEmpty()) {state="waiting_ingress";return;}
        var proposed=register(verified);
        if(proposed.acknowledgedAt()>0 && now-proposed.acknowledgedAt()<60_000) {state="synced";return;}
        String result=connections.sendPool(scope.connection(),scope.poolId(),scope.tunnelId(),scope.alias(),proposed.revision(),proposed.addresses());
        if("synced".equals(result)) {
            jdbc.update("UPDATE traffic_pool_dns_snapshot SET acknowledged_at=? WHERE pool_id=? AND revision=?",
                    clock.millis(),scope.poolId(),proposed.revision());
        }
        state=result;
    }

    private Snapshot snapshot(boolean update) {
        var rows=jdbc.query("SELECT revision,addresses,acknowledged_at FROM traffic_pool_dns_snapshot WHERE pool_id=?"
                +(update?" FOR UPDATE":""),(r,i)->new Snapshot(r.getLong(1),JSON.parseArray(r.getString(2),String.class),r.getLong(3)),scope.poolId());
        return rows.isEmpty()?null:rows.getFirst();
    }

    private Snapshot register(List<String> addresses) {
        Snapshot current=snapshot(false);
        if(current!=null && current.addresses().equals(addresses)) return current;
        return tx.execute(status->{
            jdbc.update("INSERT INTO traffic_pool_dns_snapshot(pool_id,revision,addresses,acknowledged_at) VALUES (?,0,'[]',0) "
                    +"ON DUPLICATE KEY UPDATE pool_id=pool_id",scope.poolId());
            Snapshot old=snapshot(true);
            if(old.addresses().equals(addresses)) return old;
            long next=Math.max(old.revision()+1,clock.millis());
            jdbc.update("UPDATE traffic_pool_dns_snapshot SET revision=?,addresses=?,acknowledged_at=0 WHERE pool_id=?",
                    next,JSON.toJSONString(addresses),scope.poolId());
            return new Snapshot(next,addresses,0);
        });
    }
}
