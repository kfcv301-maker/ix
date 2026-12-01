package com.admin.service.impl;

import com.admin.entity.StatisticsFlow;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Deltas between adjacent, timestamped account snapshots. */
final class HourlyFlowStatistics {
    static final long HOUR_MS = 3_600_000L;
    private static final DateTimeFormatter LABEL = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Asia/Shanghai"));

    private HourlyFlowStatistics() { }

    static long hour(long timestamp) {
        return Math.floorDiv(timestamp, HOUR_MS) * HOUR_MS;
    }

    static List<StatisticsFlow> build(Long userId, long currentHour, List<StatisticsFlow> latestFirst) {
        var totals = new HashMap<Long, Long>();
        for (StatisticsFlow sample : latestFirst) {
            if (sample.getCreatedTime() != null && sample.getTotalFlow() != null && sample.getTotalFlow() >= 0) {
                totals.putIfAbsent(hour(sample.getCreatedTime()), sample.getTotalFlow());
            }
        }
        var result = new ArrayList<StatisticsFlow>(24);
        for (int index = 0; index < 24; index++) {
            long timestamp = currentHour - index * HOUR_MS;
            Long total = totals.get(timestamp);
            Long previous = totals.get(timestamp - HOUR_MS);
            var bucket = new StatisticsFlow();
            bucket.setUserId(userId);
            bucket.setCreatedTime(timestamp);
            bucket.setTime(LABEL.format(Instant.ofEpochMilli(timestamp)));
            bucket.setTotalFlow(total);
            // Missing baselines, interrupted schedules and resets are gaps.
            if (total != null && previous != null && total >= previous) {
                bucket.setFlow(total - previous);
            }
            result.add(bucket);
        }
        return result;
    }
}
