package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.RecordingTransport;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.violation.ActionThreshold;
import dev.vaplus.anticheat.violation.ViolationAction;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AutoPot, CrystalAura, InteractReach and KeepSprint checks")
class NewCombatChecksTest {

    @Test
    @DisplayName("the combat module lists all four descriptors")
    void registered() {
        List<?> descriptors = List.of(CombatChecksModule.descriptors());
        assertTrue(descriptors.contains(AutoPotCheck.DESCRIPTOR));
        assertTrue(descriptors.contains(CrystalAuraCheck.DESCRIPTOR));
        assertTrue(descriptors.contains(InteractReachCheck.DESCRIPTOR));
        assertTrue(descriptors.contains(KeepSprintCheck.DESCRIPTOR));
    }

    @Nested
    @DisplayName("AutoPot")
    class AutoPot {

        private AutoPotCheck check() {
            TestContexts.Harness harness = TestContexts.builder()
                    .check(AutoPotCheck.DESCRIPTOR, AutoPotCheck::new).build();
            return harness.newPlayer().checks().get(AutoPotCheck.class);
        }

        private void silentThrow(AutoPotCheck check) {
            check.onPitch(10f);
            check.onPitch(89f);
            check.onUse();
            check.onPitch(10.5f);
        }

        @Test
        @DisplayName("snap down, use, snap back to the start pitch flags after the buffer")
        void silentThrows() {
            AutoPotCheck check = check();
            silentThrow(check);
            silentThrow(check);
            assertEquals(0, check.violationCount(), "buffer limit 2");
            silentThrow(check);
            assertEquals(1, check.violationCount());
        }

        @Test
        @DisplayName("a human flick down and back that lands 2 degrees off never flags")
        void humanFlick() {
            AutoPotCheck check = check();
            for (int i = 0; i < 20; i++) {
                check.onPitch(10f);
                check.onPitch(88f);
                check.onUse();
                check.onPitch(12f);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("a human look down that stays down or turns slowly never flags")
        void human() {
            AutoPotCheck check = check();
            for (int i = 0; i < 10; i++) {
                check.onPitch(10f);
                check.onPitch(40f);
                check.onPitch(85f);
                check.onUse();
                check.onPitch(84f);
                check.onPitch(60f);
                check.onPitch(30f);
            }
            assertEquals(0, check.violationCount());
        }
    }

    @Nested
    @DisplayName("CrystalAura")
    class CrystalAura {

        private static final int BASE_X = -3;
        private static final int LOOPS_TO_FLAG = 2 * CrystalAuraCheck.DEFAULT_CYCLE_SAMPLES;
        private final TestContexts.Harness harness = TestContexts.builder()
                .check(CrystalAuraCheck.DESCRIPTOR, CrystalAuraCheck::new).build();
        private final PlayerData player = harness.newPlayer();
        private final RecordingTransport transport = harness.lastTransport();
        private final CrystalAuraCheck check = player.checks().get(CrystalAuraCheck.class);
        private int acked;
        private int nextId = 100;
        private int sequence;

        private void configure(boolean shadow, boolean tickEnd, boolean checkLoop) {
            if (tickEnd) {
                player.enableTickEndMode();
            }
            harness.applySettings(player, descriptor -> new CheckSettings(true, 1.0, 0.1, 4.0, 0.0, 1.0, 1.0,
                    List.of(new ActionThreshold(1, 0, List.of(new ViolationAction.Kick(null)))),
                    new CheckOptions(Map.of("log-only", shadow, "check-place-break", checkLoop))));
        }

        private void ticks(int count) {
            for (int i = 0; i < count; i++) {
                harness.time.advanceMillis(50);
                player.onClientTick();
            }
        }

        private void spawn(int id, int x) {
            List<Runnable> afterSend = new ArrayList<>();
            check.onCrystalSpawn(id, x + 0.5, 65.0, 2.5, afterSend);
            afterSend.forEach(Runnable::run);
        }

        private void remove(int id) {
            List<Runnable> afterSend = new ArrayList<>();
            check.onEntitiesRemoved(new int[]{id}, afterSend);
            afterSend.forEach(Runnable::run);
        }

        private void echoMarkers() {
            List<Integer> ids = transport.markerIds();
            for (; acked < ids.size(); acked++) {
                player.acks().onPong(ids.get(acked));
            }
        }

        private void swing() {
            check.onSwing(InteractionHand.MAIN_HAND);
        }

        private void attack(int id) {
            player.entityAttack().assign(id, EntityAttack.Kind.ATTACK, false, 0, 0, 0, harness.time.nanoTime());
            player.checks().dispatchAttack(player.entityAttack());
            swing();
        }

        private void place(int baseX) {
            player.interaction().assignPlace(baseX, 64, 2, BlockFace.UP, 0.5f, 1f, 0.5f,
                    InteractionHand.MAIN_HAND, ++sequence, false, harness.time.nanoTime());
            player.checks().dispatchInteraction(player.interaction());
            swing();
        }

        private void coldAttack(int reaction) {
            ticks(5);
            int id = nextId++;
            spawn(id, BASE_X);
            echoMarkers();
            ticks(reaction);
            attack(id);
        }

        /** Each direction takes client ticks; speed is measured from receipt, not from sending. */
        private int startCycle(int spawnX, int ackDelay) {
            place(BASE_X);
            ticks(1);
            int id = nextId++;
            spawn(id, spawnX);
            ticks(ackDelay);
            echoMarkers();
            return id;
        }

        private void finishCycle(int id, boolean ackRemoval) {
            attack(id);
            ticks(1);
            remove(id);
            ticks(1);
            if (ackRemoval) {
                echoMarkers();
            }
        }

        private void fastCycles(int count) {
            for (int i = 0; i < count; i++) {
                int id = startCycle(BASE_X, 1 + i % 2);
                ticks(i % 2);
                finishCycle(id, true);
            }
        }

        @Test
        @DisplayName("instant breaks in a row flag (two runs of five: buffer limit 1)")
        void instant() {
            for (int i = 0; i < CrystalAuraCheck.DEFAULT_SAMPLES; i++) {
                coldAttack(0);
            }
            assertEquals(0, check.violationCount());
            for (int i = 0; i < CrystalAuraCheck.DEFAULT_SAMPLES; i++) {
                coldAttack(1);
            }
            assertEquals(1, check.violationCount());
            assertTrue(harness.alerts.alerts().getFirst().details().startsWith("signal=spawn-reaction"));
        }

        @Test
        @DisplayName("human reactions, and a player already clicking, never flag")
        void human() {
            for (int i = 0; i < 20; i++) {
                coldAttack(4 + i % 3);
            }
            for (int i = 0; i < 20; i++) {
                ticks(5);
                swing();
                int id = nextId++;
                spawn(id, BASE_X);
                echoMarkers();
                attack(id);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("a clean Argon-style place/break loop including legitimate action swings reports only in shadow")
        void fastPlacementLoop() {
            configure(true, true, true);
            fastCycles(LOOPS_TO_FLAG - 1);
            assertEquals(1.0, check.buffer());
            assertEquals(0, check.violationCount());
            fastCycles(1);
            assertEquals(1, check.violationCount());
            assertTrue(harness.alerts.alerts().getFirst().details().startsWith("[shadow] signal=place-break-loop"));
            assertTrue(harness.punishments.executions().isEmpty());
            assertTrue(harness.setbacks.requests().isEmpty());
        }

        @Test
        @DisplayName("occasional misses and quick attacks without equally quick replacements break the loop")
        void variableManualPlay() {
            configure(true, true, true);
            for (int i = 0; i < 3 * LOOPS_TO_FLAG; i++) {
                int id = startCycle(BASE_X, 1);
                if (i % 4 == 1) {
                    swing(); // no action explains this extra swing
                }
                finishCycle(id, true);
                if (i % 4 == 3) {
                    ticks(3);
                }
            }
            assertEquals(0.0, check.buffer());
            assertEquals(0, check.violationCount());
        }

        @Test
        void wrongBaseOrUnacknowledgedRemovalsDoNotCount() {
            configure(true, true, true);
            for (int i = 0; i < LOOPS_TO_FLAG; i++) {
                finishCycle(startCycle(BASE_X + 1, 1), true);
            }
            for (int i = 0; i < LOOPS_TO_FLAG; i++) {
                // The next placement arrives before this removal is acknowledged. That late echo
                // must not promote the new candidate to a continuation of the old chain.
                finishCycle(startCycle(BASE_X, 1), false);
            }
            echoMarkers();
            assertEquals(0.0, check.buffer());
        }

        @Test
        void outOfOrderSpawnEchoCannotStartALoop() {
            configure(true, true, true);
            for (int i = 0; i < LOOPS_TO_FLAG; i++) {
                place(BASE_X);
                ticks(1);
                int id = nextId++;
                spawn(id, BASE_X);
                player.acks().sendMarker();
                player.acks().onPong(transport.lastMarkerId());
                acked = transport.markerIds().size();
                finishCycle(id, true);
            }
            assertEquals(0.0, check.buffer());
        }

        @Test
        void shortRunsSeparatedByAPauseDoNotCombineEvenWithoutMovement() {
            configure(true, true, true);
            fastCycles(CrystalAuraCheck.DEFAULT_CYCLE_SAMPLES);
            assertEquals(1.0, check.buffer());
            harness.time.advanceMillis(1_500);
            fastCycles(CrystalAuraCheck.DEFAULT_CYCLE_SAMPLES);
            assertEquals(1.0, check.buffer());
            assertEquals(0, check.violationCount());
        }

        @Test
        void respawnDiscardsPendingMarkersAndCycleHistory() {
            configure(true, true, true);
            fastCycles(CrystalAuraCheck.DEFAULT_CYCLE_SAMPLES - 1);
            finishCycle(startCycle(BASE_X, 1), false);
            player.checks().resetAll();
            echoMarkers();
            fastCycles(CrystalAuraCheck.DEFAULT_CYCLE_SAMPLES - 1);
            assertEquals(0.0, check.buffer());
        }

        @ParameterizedTest(name = "shadow={0}, tick ends={1}, loop enabled={2}")
        @CsvSource({"false, true, true", "true, false, true", "true, true, false"})
        void placementLoopRequiresShadowTickEndsAndEnabledOption(boolean shadow, boolean tickEnd, boolean option) {
            configure(shadow, tickEnd, option);
            for (int i = 0; i < LOOPS_TO_FLAG; i++) {
                finishCycle(startCycle(BASE_X, 1), true);
            }
            assertEquals(0.0, check.buffer());
            assertEquals(0, check.violationCount());
        }
    }

    @Nested
    @DisplayName("InteractReach")
    class InteractReach {

        private NearbyPlayers tracked;
        private PlayerData player;

        private void interact(InteractReachCheck check, int entity) {
            player.onClientTick();
            check.onInteract(entity);
        }

        private InteractReachCheck check() {
            SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
            VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
            TestContexts.Harness harness = TestContexts.builder()
                    .module(simulation)
                    .module(visibility)
                    .check(InteractReachCheck.DESCRIPTOR, p -> new InteractReachCheck(p, visibility.nearbyKey()))
                    .build();
            player = harness.newPlayer();
            player.movement().applyPosition(0.5, 64.0, 0.5);
            player.movement().applyPosition(0.5, 64.0, 0.5);
            tracked = player.component(visibility.nearbyKey());
            return player.checks().get(InteractReachCheck.class);
        }

        @Test
        @DisplayName("mounting a boat 6 blocks away flags, one 3 blocks away does not")
        void vehicleReach() {
            InteractReachCheck check = check();
            tracked.spawn(7, 0.5, 64.0, 3.5, false, 1.375, 0.5625);
            tracked.spawn(8, 0.5, 64.0, 7.5, false, 1.375, 0.5625);
            for (int i = 0; i < 5; i++) {
                interact(check, 7);
            }
            assertEquals(0, check.violationCount());
            interact(check, 8);
            check.onInteract(8); // same tick: INTERACT_AT + INTERACT of one click, judged once
            interact(check, 8);
            assertEquals(0, check.violationCount(), "buffer limit 2");
            interact(check, 8);
            assertEquals(1, check.violationCount());
        }

        @Test
        @DisplayName("a fast ice boat clicked where the client still saw it never flags")
        void movingBoat() {
            InteractReachCheck check = check();
            tracked.spawn(9, 0.5, 64.0, 2.5, false, 1.375, 0.5625);
            for (int i = 0; i < 6; i++) {
                // 1.2 blocks per update away from the player: far beyond the range by the time it arrives
                tracked.moveBy(9, 0.0, 0.0, 1.2);
                interact(check, 9);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("untracked entities are not judged")
        void untracked() {
            InteractReachCheck check = check();
            for (int i = 0; i < 5; i++) {
                interact(check, 99);
            }
            assertEquals(0, check.violationCount());
        }
    }

    @Test
    @DisplayName("KeepSprint attack strength follows vanilla getAttackStrengthScale(0.5)")
    void keepSprintStrength() {
        TestContexts.Harness harness = TestContexts.builder().build();
        PlayerData player = harness.newPlayer();
        KeepSprintCheck check = new KeepSprintCheck(player, null, null, null);
        check.onCooldownReset();
        long now = player.clientTicks();
        // vanilla attack speed 4.0: delay 5 ticks
        assertEquals(0.1, check.attackStrength(now), 1e-9);
        assertEquals(1.0, check.attackStrength(now + 5), 1e-9);
    }
}
