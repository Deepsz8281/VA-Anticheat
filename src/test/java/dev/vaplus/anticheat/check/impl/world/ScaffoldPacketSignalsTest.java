package dev.vaplus.anticheat.check.impl.world;

import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import dev.vaplus.anticheat.movement.LookChange;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.RecordingDebugSink;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockPos;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Scaffold: Grim InvalidPlaceFace, MultiPlace and DuplicateRotPlace")
class ScaffoldPacketSignalsTest {

    private final SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
    private final RecordingDebugSink debug = new RecordingDebugSink("scaffold");
    private final TestContexts.Harness harness = TestContexts.builder()
            .module(simulation)
            .module(new VisibilityChecksModule(simulation))
            .debug(debug)
            .build();
    private final PlayerData player = harness.newPlayer();
    private final ScaffoldCheck check = player.checks().get(ScaffoldCheck.class);
    private final WorldMirror world = player.component(simulation.worldMirrorKey());
    private float yaw;

    ScaffoldPacketSignalsTest() {
        player.enableTickEndMode();
        player.movement().applyPosition(0.5, 64.0, 0.5);
        player.movement().applyPosition(0.5, 64.0, 0.5);
        for (int x = 0; x <= 2; x++) {
            world.setBlock(new BlockPos(x, 63, 0), VanillaBlocks.STONE);
        }
    }

    private boolean flagged(String signal) {
        return harness.alerts.alerts().stream()
                .anyMatch(a -> a.check() == check && a.details().startsWith("signal=" + signal));
    }

    private void place(int x) {
        place(x, 0.5f, InteractionHand.MAIN_HAND);
    }

    private void place(int x, float cursorX, InteractionHand hand) {
        player.interaction().assignPlace(x, 63, 0, BlockFace.UP, cursorX, 1f, 0.5f, hand, 0, false, 0L);
        player.checks().dispatchInteraction(player.interaction());
    }

    private void turn(float delta) {
        LookChange change = new LookChange();
        change.assign(yaw, 80f, yaw + delta, 80f, false, 0L);
        yaw += delta;
        player.checks().dispatchRotation(change);
    }

    @Test
    @DisplayName("invalid-face: face ids outside 0..5 flag at once")
    void invalidFace() {
        check.onPlaceFaceId(5);
        assertEquals(0, check.violationCount());
        check.onPlaceFaceId(6);
        assertTrue(flagged("invalid-face"));
    }

    @Test
    @DisplayName("multi: confirmed different same-hand targets score at most once per tick")
    void multi() {
        for (int i = 0; i < 3; i++) {
            place(0);
            place(0);
            player.onClientTick();
        }
        assertEquals(0.0, check.buffer());

        place(0);
        place(1);
        assertEquals(2.0, check.buffer());
        place(2);
        assertEquals(0, check.violationCount(), "a second difference in one tick is not independent evidence");
        player.onClientTick();
        place(0);
        place(1);
        assertTrue(flagged("multi"), harness.alerts.alerts()::toString);
    }

    @Test
    void offhandFallbackAndCursorOnlyChangesDoNotScore() {
        for (int i = 0; i < 8; i++) {
            place(0);
            place(0, 0.65f, InteractionHand.MAIN_HAND);
            place(1, 0.5f, InteractionHand.OFF_HAND);
            player.onClientTick();
        }
        assertTrue(debug.saw("signal=multi"));
        assertEquals(0.0, check.buffer());
        assertEquals(0, check.violationCount());
    }

    @Test
    void unknownOrPendingTargetsDoNotScore() {
        world.pending().markBlock(3, 63, 0);
        for (int i = 0; i < 8; i++) {
            place(0);
            place(7); // not mirrored
            player.onClientTick();
            place(0);
            place(2); // mirrored, but adjacent to a pending block change
            player.onClientTick();
        }
        assertEquals(0.0, check.buffer());
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("duplicate-rotation: repeated turns appear in debug, but never add evidence")
    void duplicateRotation() {
        float[] human = {12.3f, 9.8f, 14.1f, 11.7f, 10.2f, 13.6f};
        for (float delta : human) {
            place(0);
            turn(delta);
            player.onClientTick();
        }
        assertFalse(debug.saw("signal=duplicate-rotation"));
        for (int i = 0; i < 12; i++) {
            place(0);
            turn(i % 2 == 0 ? 45f : -45f);
            player.onClientTick();
        }
        assertTrue(debug.saw("signal=duplicate-rotation (diagnostic only)"));
        assertEquals(0.0, check.buffer());
        assertEquals(0, check.violationCount());
    }
}
