package dev.vaplus.anticheat.pipeline;

import com.github.retrooper.packetevents.protocol.player.GameMode;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.ExemptionState;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.RecordingTransport;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.testutil.TestContexts.Harness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Exemption sources: WORLD_CHANGE and RIPTIDE are granted from server packets")
class ExemptionSourcesTest {

    private static void tick(PlayerData player, int ticks) {
        for (int i = 0; i < ticks; i++) {
            player.onClientTick();
        }
    }

    @Nested
    @DisplayName("WORLD_CHANGE (GameStateTracker)")
    class WorldChange {

        private final Harness harness = TestContexts.builder().module(new CoreTrackingModule(false, false)).build();
        private final PlayerData player = harness.newPlayer();
        private final RecordingTransport transport = harness.lastTransport();
        private final GameStateTracker tracker =
                (GameStateTracker) harness.context.setup().outboundTrackers().get(0);

        private void respawn(String world) {
            List<Runnable> afterSend = new ArrayList<>();
            tracker.onRespawn(player, afterSend, GameMode.SURVIVAL, (byte) 0, world);
            afterSend.forEach(Runnable::run);
        }

        private void ack(int index) {
            player.acks().onPong(transport.markerIds().get(index));
        }

        @Test
        @DisplayName("respawn into another world holds WORLD_CHANGE between the markers, then grants it")
        void otherWorld() {
            ExemptionState exemptions = player.exemptions();
            tracker.onJoin(player, GameMode.SURVIVAL, "minecraft:overworld");
            respawn("minecraft:the_nether");
            assertFalse(exemptions.isActive(ExemptionCause.WORLD_CHANGE), "nothing before the first acknowledgement");
            ack(0);
            assertTrue(exemptions.isActive(ExemptionCause.WORLD_CHANGE));
            ack(1);
            assertEquals(GameStateTracker.WORLD_CHANGE_TICKS, exemptions.ticksLeft(ExemptionCause.WORLD_CHANGE));
            tick(player, GameStateTracker.WORLD_CHANGE_TICKS);
            assertFalse(exemptions.isActive(ExemptionCause.WORLD_CHANGE));
        }

        @Test
        @DisplayName("respawn in the same world (death) is RESPAWN only")
        void sameWorld() {
            tracker.onJoin(player, GameMode.SURVIVAL, "minecraft:overworld");
            respawn("minecraft:overworld");
            ack(0);
            ack(1);
            assertTrue(player.exemptions().isActive(ExemptionCause.RESPAWN));
            assertFalse(player.exemptions().isActive(ExemptionCause.WORLD_CHANGE));
        }

        @Test
        @DisplayName("the new world becomes the reference for the next respawn")
        void chained() {
            tracker.onJoin(player, GameMode.SURVIVAL, "minecraft:overworld");
            respawn("minecraft:the_nether");
            ack(0);
            ack(1);
            tick(player, GameStateTracker.WORLD_CHANGE_TICKS + 1);
            respawn("minecraft:the_nether");
            ack(2);
            ack(3);
            assertFalse(player.exemptions().isActive(ExemptionCause.WORLD_CHANGE));
        }

        @Test
        @DisplayName("an unknown world name never grants WORLD_CHANGE")
        void unknownWorld() {
            tracker.onJoin(player, GameMode.SURVIVAL, null);
            respawn("minecraft:the_nether");
            ack(0);
            ack(1);
            assertFalse(player.exemptions().isActive(ExemptionCause.WORLD_CHANGE));
        }
    }

    @Nested
    @DisplayName("RIPTIDE (PoseFlagsTracker, server's living-entity spin flag)")
    class Riptide {

        private final SimulationModule simulation = new SimulationModule();
        private final Harness harness = TestContexts.builder().module(simulation).build();
        private final PlayerData player = harness.newPlayer();
        private final PoseFlagsTracker tracker = new PoseFlagsTracker(simulation.velocityKey());

        private void living(int flags) {
            List<Runnable> afterSend = new ArrayList<>();
            tracker.onLivingFlags(player, afterSend, flags);
            afterSend.forEach(Runnable::run);
        }

        private void ackAll() {
            for (int id : harness.lastTransport().markerIds()) {
                player.acks().onPong(id);
            }
        }

        @Test
        @DisplayName("spin flag on grants RIPTIDE at once")
        void spinOn() {
            living(PoseFlagsTracker.RIPTIDE_BIT);
            assertTrue(player.exemptions().isActive(ExemptionCause.RIPTIDE));
            assertEquals(PoseFlagsTracker.RIPTIDE_TICKS, player.exemptions().ticksLeft(ExemptionCause.RIPTIDE));
        }

        @Test
        @DisplayName("spin flag off grants the trailing momentum window once the client acknowledged it")
        void spinOff() {
            living(PoseFlagsTracker.RIPTIDE_BIT);
            tick(player, PoseFlagsTracker.RIPTIDE_TICKS);
            assertFalse(player.exemptions().isActive(ExemptionCause.RIPTIDE));
            living(0);
            assertFalse(player.exemptions().isActive(ExemptionCause.RIPTIDE), "not before the acknowledgement");
            ackAll();
            assertEquals(PoseFlagsTracker.RIPTIDE_AFTER_TICKS, player.exemptions().ticksLeft(ExemptionCause.RIPTIDE));
        }

        @Test
        @DisplayName("hand-active alone (eating, bow) does not grant RIPTIDE")
        void handActiveOnly() {
            living(0x01);
            living(0);
            ackAll();
            assertFalse(player.exemptions().isActive(ExemptionCause.RIPTIDE));
        }
    }
}
