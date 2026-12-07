package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.RecordingTransport;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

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

        private PlayerData player;
        private RecordingTransport transport;
        private int acked;

        private CrystalAuraCheck check() {
            TestContexts.Harness harness = TestContexts.builder()
                    .check(CrystalAuraCheck.DESCRIPTOR, CrystalAuraCheck::new).build();
            player = harness.newPlayer();
            transport = harness.lastTransport();
            return player.checks().get(CrystalAuraCheck.class);
        }

        private void ticks(int count) {
            for (int i = 0; i < count; i++) {
                player.onClientTick();
            }
        }

        /** A crystal appears (client processed the spawn), then is broken after {@code reaction} ticks. */
        private void crystal(CrystalAuraCheck check, int id, int reaction) {
            ticks(20);
            List<Runnable> afterSend = new ArrayList<>();
            check.onCrystalSpawn(id, afterSend);
            afterSend.forEach(Runnable::run);
            List<Integer> ids = transport.markerIds();
            for (; acked < ids.size(); acked++) {
                player.acks().onPong(ids.get(acked));
            }
            ticks(reaction);
            check.onCrystalAttack(id);
        }

        @Test
        @DisplayName("instant breaks in a row flag (two runs of five: buffer limit 1)")
        void instant() {
            CrystalAuraCheck check = check();
            for (int i = 0; i < CrystalAuraCheck.DEFAULT_SAMPLES; i++) {
                crystal(check, 100 + i, 0);
            }
            assertEquals(0, check.violationCount());
            for (int i = 0; i < CrystalAuraCheck.DEFAULT_SAMPLES; i++) {
                crystal(check, 110 + i, 1);
            }
            assertEquals(1, check.violationCount());
        }

        @Test
        @DisplayName("human reactions, and a player already clicking, never flag")
        void human() {
            CrystalAuraCheck check = check();
            for (int i = 0; i < 20; i++) {
                crystal(check, 200 + i, 4 + i % 3);
            }
            for (int i = 0; i < 20; i++) {
                ticks(20);
                check.onSwing();
                List<Runnable> afterSend = new ArrayList<>();
                check.onCrystalSpawn(300 + i, afterSend);
                afterSend.forEach(Runnable::run);
                List<Integer> ids = transport.markerIds();
                for (; acked < ids.size(); acked++) {
                    player.acks().onPong(ids.get(acked));
                }
                check.onCrystalAttack(300 + i);
            }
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
