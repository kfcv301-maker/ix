package com.admin.service.impl;

import com.admin.entity.StatisticsFlow;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static com.admin.service.impl.HourlyFlowStatistics.HOUR_MS;
import static org.junit.jupiter.api.Assertions.*;

class HourlyFlowStatisticsTest {
    private static final long MIDNIGHT = Instant.parse("2026-11-30T16:00:00Z").toEpochMilli();

    @Test
    void adjacentSamplesAcrossMidnightUseAbsoluteTimesAndIgnoreStoredSpikes() {
        var chart = HourlyFlowStatistics.build(12L, MIDNIGHT, List.of(
                sample(MIDNIGHT+100, 10_120),
                sample(MIDNIGHT+50, 10_115),
                sample(MIDNIGHT-HOUR_MS, 10_000),
                sample(MIDNIGHT-24*HOUR_MS, 9_500)
        ));
        assertEquals(24, chart.size());
        assertEquals("00:00", chart.getFirst().getTime());
        assertEquals("23:00", chart.get(1).getTime());
        assertEquals(120L, chart.getFirst().getFlow());
        assertNull(chart.get(1).getFlow());
        assertNull(chart.getLast().getFlow());
    }

    @Test
    void missingHoursNeverReuseAnOldSampleAndResetIsAGap() {
        var chart = HourlyFlowStatistics.build(12L, MIDNIGHT+2*HOUR_MS, List.of(
                sample(MIDNIGHT+2*HOUR_MS, 90),
                sample(MIDNIGHT+HOUR_MS, 60),
                sample(MIDNIGHT, 10_000),
                sample(MIDNIGHT-2*HOUR_MS, 3_000),
                sample(MIDNIGHT-24*HOUR_MS, 75)
        ));
        assertEquals(30L, chart.getFirst().getFlow());
        assertNull(chart.get(1).getFlow());
        assertNull(chart.get(2).getFlow());
        assertNull(chart.get(3).getFlow());
    }

    private StatisticsFlow sample(long time, long total) {
        var s = new StatisticsFlow();
        s.setCreatedTime(time);
        s.setTotalFlow(total);
        s.setFlow(999_999L);
        return s;
    }
}
