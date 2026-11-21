package dev.vaplus.anticheat.check.impl.world;

import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.testutil.TestContexts.Harness;
import dev.vaplus.anticheat.world.mirror.ArrayColumnStorage;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.ArrayList;
import java.util.List;

/** Shared world for the freecam pattern/bait tests: stone up to y=63, air above, chunks -2..1. */
final class FreecamBaitFixture {

    static final int AIR = 0;
    static final int STONE = 1;
    static final int CHEST = 77;

    static final BlockSnapshot AIR_BLOCK =
            new BlockSnapshot(VanillaBlocks.AIR, VanillaBlocks.properties(VanillaBlocks.AIR), true);
    static final BlockSnapshot STONE_BLOCK =
            new BlockSnapshot(VanillaBlocks.STONE, VanillaBlocks.DEFAULT_PROPERTIES, true);

    static final BlockStateResolver RESOLVER = id -> switch (id) {
        case AIR -> AIR_BLOCK;
        case STONE -> STONE_BLOCK;
        default -> BlockSnapshot.UNKNOWN;
    };

    /** One sent block change. */
    record Sent(int x, int y, int z, int stateId) {
    }

    final Harness harness;
    final PlayerData player;
    final SimulationModule simulation;
    final List<Sent> sent = new ArrayList<>();

    FreecamBaitFixture(boolean solidGround) {
        simulation = new SimulationModule(RESOLVER);
        harness = TestContexts.builder()
                .module(simulation)
                .module(new VisibilityChecksModule(simulation, block -> CHEST,
                        (p, x, y, z, id) -> sent.add(new Sent(x, y, z, id))))
                .build();
        player = harness.newPlayer();
        WorldMirror world = player.component(simulation.worldMirrorKey());
        for (int cx = -2; cx <= 1; cx++) {
            for (int cz = -2; cz <= 1; cz++) {
                ArrayColumnStorage column = new ArrayColumnStorage(-64, 384);
                if (solidGround) {
                    column.fillLayers(-64, 63, STONE).fillLayers(64, 100, AIR);
                } else {
                    column.fillLayers(-64, 100, AIR);
                }
                world.loadColumn(cx, cz, column);
            }
        }
        player.movement().applyPosition(0.5, 64.0, 0.5);
        player.movement().applyRotation(0.0f, 0.0f);
        player.movement().applyFlags(true, false);
    }

    FreecamBaitCheck bait() {
        return player.checks().get(FreecamBaitCheck.class);
    }

    FreecamPatternCheck pattern() {
        return player.checks().get(FreecamPatternCheck.class);
    }

    void ticks(int count) {
        for (int i = 0; i < count; i++) {
            player.onClientTick();
        }
    }

    /** Moves the body to the position and dispatches the movement update. */
    void moveTo(double x, double y, double z) {
        double fromX = player.movement().x();
        double fromY = player.movement().y();
        double fromZ = player.movement().z();
        player.movement().applyPosition(x, y, z);
        player.movementUpdate().assign(fromX, fromY, fromZ, x, y, z, true, true, false,
                true, false, false, 1, 0L);
        player.checks().dispatchPosition(player.movementUpdate());
    }
}
