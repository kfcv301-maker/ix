package com.admin.common.service;

import com.admin.common.dto.GostConfigDto;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Passive inventories only. New pool members wait for their next actual Agent report after rule recovery. */
public final class TrafficPoolInventory {
    private TrafficPoolInventory() { }
    record Snapshot(Set<String> names,Map<String,Long> connections,long at,String connection) { }
    private static final Map<Long,Snapshot> snapshots=new ConcurrentHashMap<>();
    public static synchronized void record(long node,GostConfigDto config,long now) {
        if(config==null || config.getServices()==null)return;
        var continuity=com.admin.common.utils.WebSocketServer.continuitySample(node,now);
        if(continuity==null){snapshots.remove(node);return;}
        snapshots.entrySet().removeIf(e->now-e.getValue().at>1800000);
        if(snapshots.size()>=512 && !snapshots.containsKey(node) || config.getServices().size()>8192)return;
        var names=new HashSet<String>();
        var connections=new HashMap<String,Long>();
        for(var item:config.getServices()) {
            if(item==null || item.getName()==null) continue;
            if(item.getName().length()>200) return;
            if(!names.add(item.getName())) {
                connections.remove(item.getName());
                continue;
            }
            var status=item.getStatus();
            if(status==null) continue;
            var count=status.getActiveConnections();
            // Older Agents' packet statistics never counted UDP sessions.
            if(count==null && item.getName().endsWith("_tcp") && status.getStats()!=null)
                count=status.getStats().getCurrentConns();
            if(count!=null && count>=0) connections.put(item.getName(),count);
        }
        int others=snapshots.entrySet().stream().filter(e->e.getKey()!=node).mapToInt(e->e.getValue().names.size()).sum();
        if(others+names.size()>65536)return;
        snapshots.put(node,new Snapshot(Set.copyOf(names),Map.copyOf(connections),now,continuity.epoch()+":"+continuity.session()));
    }
    static Set<String> names(long node,long now) {
        var current=current(node,now);
        return current==null?null:current.names;
    }
    static Snapshot current(long node,long now) {
        var s=snapshots.get(node);var continuity=com.admin.common.utils.WebSocketServer.continuitySample(node,now);
        return s==null || continuity==null || !s.connection.equals(continuity.epoch()+":"+continuity.session()) || now<s.at || now-s.at>1800000?null:s;
    }
}
