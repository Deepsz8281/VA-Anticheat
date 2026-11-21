package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * NoSlow speed bound: hopping or jumping while eating (the candidate rule only judges plain ground
 * ticks). Movement is generated with vanilla's per-tick formulas: air {@code v·0.91 + 0.02·1.3·input},
 * sprint-jump tick {@code v·0.546 + 0.2 + 0.13·input}; NoSlow uses input 0.98, vanilla 0.98·0.2.
 */
@DisplayName("NoSlowCheck speed bound (jumps and air ticks while using an item)")
class NoSlowBoundTest {

    private static NoSlowCheck check(boolean sprinting) {
        SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
        TestContexts.Harness harness = TestContexts.builder().module(simulation)
                .module(new MovementChecksModule(simulation)).build();
        PlayerData player = harness.newPlayer();
        player.pose().sprinting(sprinting);
        return player.checks().get(NoSlowCheck.class);
    }

    /** Sprint bunny hop for {@code ticks}: one jump tick, then 11 air ticks. */
    private static void hop(NoSlowCheck check, double input, int ticks) {
        double moved = 0.28;
        double dy = 0.0;
        for (int tick = 0; tick < ticks; tick++) {
            double previous = moved;
            double previousDy = dy;
            if (tick % 12 == 0) {
                moved = previous * 0.546 + 0.2 + 0.13 * input;
                dy = 0.42;
            } else {
                moved = previous * 0.91 + 0.02 * 1.3 * input;
                dy = dy - 0.08;
            }
            check.judgeBound(moved, previous, dy, previousDy);
        }
    }

    @Test
    @DisplayName("NoSlow bunny hop while eating flags within two hops")
    void noSlowHopFlags() {
        NoSlowCheck check = check(true);
        hop(check, 0.98, 24);
        assertTrue(check.violationCount() >= 1, "violations=" + check.violationCount());
    }

    @Test
    @DisplayName("a vanilla (slowed) sprint hop while eating never flags")
    void slowedHopIsLegit() {
        NoSlowCheck check = check(true);
        hop(check, 0.98 * 0.2, 600);
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("air momentum after starting to eat mid-jump decays without flagging")
    void coastingInAir() {
        NoSlowCheck check = check(true);
        double moved = 0.36;
        for (int tick = 0; tick < 40; tick++) {
            double previous = moved;
            moved = previous * 0.91 + 0.02 * 1.3 * 0.98 * 0.2;
            check.judgeBound(moved, previous, -0.08, -0.08);
        }
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("slowed walking and walking on blue ice stay below the bound")
    void groundIsLegit() {
        NoSlowCheck check = check(false);
        double normal = 0.0;
        double ice = 0.0;
        for (int tick = 0; tick < 400; tick++) {
            double previousNormal = normal;
            normal = previousNormal * 0.546 + 0.1 * 0.98 * 0.2;
            check.judgeBound(normal, previousNormal, 0.0, 0.0);
            double previousIce = ice;
            double f = 0.989;
            ice = previousIce * f * 0.91 + 0.1 * (0.216 / (f * f * f)) * 0.98 * 0.2;
            check.judgeBound(ice, previousIce, 0.0, 0.0);
        }
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("NoSlow sprinting on the ground flags through the bound as well (plain walking: candidate rule)")
    void noSlowSprintFlags() {
        NoSlowCheck check = check(true);
        double moved = 0.28;
        for (int tick = 0; tick < 40; tick++) {
            double previous = moved;
            moved = previous * 0.546 + 0.13 * 0.98;
            check.judgeBound(moved, previous, 0.0, 0.0);
        }
        assertTrue(check.violationCount() >= 1);
    }

    @Test
    @DisplayName("a jump boost is only granted while the client claims to sprint")
    void jumpBoostNeedsSprint() {
        NoSlowCheck walking = check(false);
        double bound = walking.speedBound(0.1);
        assertTrue(bound < 0.2, "bound without boost " + bound);
        walking.judgeBound(0.3, 0.1, 0.42, 0.0);
        walking.judgeBound(0.3, 0.1, 0.42, 0.0);
        assertTrue(walking.violationCount() >= 1, "0.3 per tick without sprinting is impossible while slowed");
    }
}
