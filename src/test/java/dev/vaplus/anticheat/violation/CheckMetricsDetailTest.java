package dev.vaplus.anticheat.violation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("CheckMetrics false-positive detail")
class CheckMetricsDetailTest {

    @Test
    @DisplayName("counts single-flag players, heavy players, shadow flags and orders the top list")
    void detail() {
        CheckMetrics metrics = new CheckMetrics(2);
        UUID heavy = UUID.randomUUID();
        for (int i = 0; i < 12; i++) {
            metrics.record(0, heavy, i % 2 == 0);
        }
        UUID twice = UUID.randomUUID();
        metrics.record(0, twice);
        metrics.record(0, twice);
        for (int i = 0; i < 3; i++) {
            metrics.record(0, UUID.randomUUID());
        }

        CheckMetrics.Detail detail = metrics.detail(0, "probe");
        assertEquals(17, detail.flags());
        assertEquals(6, detail.shadowFlags());
        assertEquals(5, detail.players());
        assertEquals(3, detail.singleFlagPlayers());
        assertEquals(1, detail.heavyPlayers());
        assertEquals(0.6, detail.singleFlagShare(), 1e-9);
        assertEquals(heavy, detail.top().get(0).getKey());
        assertEquals(12L, detail.top().get(0).getValue());
        assertEquals(twice, detail.top().get(1).getKey());

        assertEquals(0, metrics.detail(1, "empty").flags());
        assertNull(metrics.detail(5, "missing"));
        metrics.reset();
        assertEquals(0, metrics.detail(0, "probe").players());
        assertEquals(0, metrics.detail(0, "probe").shadowFlags());
    }
}
