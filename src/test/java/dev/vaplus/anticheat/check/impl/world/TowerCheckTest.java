package dev.vaplus.anticheat.check.impl.world;

import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Tower check")
class TowerCheckTest {

    private PlayerData player;

    private TowerCheck check(boolean tickEnd) {
        player = TestContexts.builder().check(TowerCheck.DESCRIPTOR, p -> new TowerCheck(p, null)).build().newPlayer();
        if (tickEnd) {
            player.enableTickEndMode();
        }
        return player.checks().get(TowerCheck.class);
    }

    /** Builds a pillar of {@code blocks} blocks, one every {@code interval} client ticks. */
    private void pillar(TowerCheck check, int blocks, int interval) {
        for (int i = 0; i < blocks; i++) {
            int y = 64 + i;
            check.onPlace(0, y, 0, 0, y + 1, 0);
            for (int t = 0; t < interval; t++) {
                player.onClientTick();
            }
        }
    }

    @Test
    @DisplayName("a block every 3 ticks flags")
    void fastTower() {
        TowerCheck check = check(true);
        pillar(check, 12, 3);
        assertEquals(1, check.violationCount(), "two windows of 5 intervals (buffer limit 1)");
    }

    @Test
    @DisplayName("jump pillaring (a block every 7-8 ticks) never flags")
    void legit() {
        TowerCheck check = check(true);
        pillar(check, 30, 7);
        pillar(check, 30, 8);
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("pillaring inside water (swimming or bubble columns rise faster) is not judged")
    void water() {
        dev.vaplus.anticheat.simulation.SimulationModule simulation =
                new dev.vaplus.anticheat.simulation.SimulationModule(dev.vaplus.anticheat.world.mirror.BlockStateResolver.NONE);
        VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
        player = TestContexts.builder().module(simulation).module(visibility).build().newPlayer();
        player.enableTickEndMode();
        dev.vaplus.anticheat.world.mirror.WorldMirror world = player.component(simulation.worldMirrorKey());
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                for (int y = 60; y <= 90; y++) {
                    world.setBlock(new dev.vaplus.anticheat.world.mirror.BlockPos(x, y, z), dev.vaplus.anticheat.world.mirror.VanillaBlocks.WATER_BLOCK);
                }
            }
        }
        TowerCheck check = player.checks().get(TowerCheck.class);
        pillar(check, 20, 2);
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("not judged without tick-end packets or away from the feet")
    void notJudged() {
        TowerCheck check = check(false);
        pillar(check, 10, 2);
        assertEquals(0, check.violationCount());
        TowerCheck other = check(true);
        for (int i = 0; i < 10; i++) {
            other.onPlace(3, 64 + i, 0, 0, 65 + i, 0);
            player.onClientTick();
        }
        assertEquals(0, other.violationCount());
    }
}
