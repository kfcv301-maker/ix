package com.admin.common.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TrafficPoolQuotaTest {

    @Test
    void onlyFreshDuplicateAddressesAreAmbiguous() {
        long now = 5_000_000L;
        var old = new TrafficPoolQuota.Quota(100, 10, 90, false, true, now - 901_000L);
        var fresh = new TrafficPoolQuota.Quota(200, 80, 120, false, true, now);
        var stopped = new TrafficPoolQuota.Quota(120, 50, 70, false, false, now);
        var accounts = Map.of(
                "first", Map.of("transferred", old, "stale-only", old, "ambiguous", fresh),
                "second", Map.of("transferred", fresh, "stopped", stopped, "ambiguous", stopped)
        );
        var joined = TrafficPoolQuota.joinQuotas(accounts,now);
        assertEquals(fresh,joined.get("transferred"));
        assertEquals(old,joined.get("stale-only"));
        assertEquals(stopped,joined.get("stopped"));
        assertFalse(joined.containsKey("ambiguous"));
    }

    @Test
    void providerStateDisambiguatesQuotaFromAnUnavailableInstance() {
        var instance = JSONObject.of("max_traffic", 200, "used_traffic", "199.90", "status", "Stopped");
        var quota = TrafficPoolQuota.readQuota(instance, 1234);
        assertEquals(100_000_000, quota.remainingBytes());
        assertFalse(quota.running());
        instance.put("status", "Running");
        instance.put("traffic_exhausted", true);
        var exhausted = TrafficPoolQuota.readQuota(instance, 1234);
        assertEquals(0, exhausted.remainingBytes());
        assertTrue(exhausted.running());
    }
}
