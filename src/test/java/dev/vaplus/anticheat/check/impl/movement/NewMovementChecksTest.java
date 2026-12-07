package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockKey;
import dev.vaplus.anticheat.world.mirror.BlockPos;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("NoWeb, EntitySpeed and SafeWalk checks")
class NewMovementChecksTest {

    private static final BlockKey COBWEB = new BlockKey("minecraft:cobweb");
    private static final BlockKey BERRY = new BlockKey("minecraft:sweet_berry_bush");

    /** Stone floor at y=63 for x,z in -2..3, air above; production movement module installed. */
    private static final class Fixture {
        final TestContexts.Harness harness;
        final PlayerData player;
        final WorldMirror world;

        Fixture() {
            SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
            harness = TestContexts.builder().module(simulation).module(new MovementChecksModule(simulation)).build();
            player = harness.newPlayer();
            player.enableTickEndMode();
            world = player.component(simulation.worldMirrorKey());
            for (int x = -2; x <= 3; x++) {
                for (int z = -2; z <= 3; z++) {
                    for (int y = 62; y <= 67; y++) {
                        world.setBlock(new BlockPos(x, y, z), y <= 63 ? VanillaBlocks.STONE : VanillaBlocks.AIR);
                    }
                }
            }
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                player.onClientTick();
            }
        }

        void move(double fromX, double toX, double dy, boolean ground) {
            MovementUpdate update = player.movementUpdate();
            update.assign(fromX, 64.0, 0.5, toX, 64.0 + dy, 0.5, ground, ground, false,
                    true, false, false, 1, harness.time.nanoTime());
            player.checks().dispatchPosition(update);
        }
    }

    @Nested
    @DisplayName("NoWeb")
    class NoWeb {

        private Fixture webbed(BlockKey key) {
            Fixture f = new Fixture();
            f.world.setBlock(new BlockPos(0, 64, 0), key);
            f.world.setBlock(new BlockPos(0, 65, 0), key);
            f.ticks(25); // past the velocity grace of a fresh player
            return f;
        }

        @Test
        @DisplayName("registered by the production movement module, experimental")
        void registered() {
            Fixture f = new Fixture();
            assertNotNull(f.player.checks().get(NoWebCheck.class));
            assertTrue(NoWebCheck.DESCRIPTOR.experimental());
        }

        @Test
        @DisplayName("walking through a cobweb at full speed flags")
        void cobwebFullSpeed() {
            Fixture f = webbed(COBWEB);
            NoWebCheck check = f.player.checks().get(NoWebCheck.class);
            for (int i = 0; i < 6; i++) {
                f.move(0.5, 0.72, 0.0, true);
            }
            assertTrue(check.violationCount() >= 1, "violations=" + check.violationCount());
            assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.details().startsWith("cobweb")));
        }

        @Test
        @DisplayName("vanilla cobweb speed (sprint x0.25) never flags, not even a sprint jump")
        void cobwebVanilla() {
            Fixture f = webbed(COBWEB);
            NoWebCheck check = f.player.checks().get(NoWebCheck.class);
            for (int i = 0; i < 20; i++) {
                f.move(0.5, 0.5 + 0.13 * 0.25, 0.0, true);
                f.move(0.5, 0.5 + 0.33 * 0.25, 0.42 * 0.05, true);
            }
            assertEquals(0, check.violationCount());
            assertEquals(0.0, check.buffer());
        }

        @Test
        @DisplayName("berry bush allows x0.8, more flags")
        void berryBush() {
            Fixture f = webbed(BERRY);
            NoWebCheck check = f.player.checks().get(NoWebCheck.class);
            for (int i = 0; i < 10; i++) {
                f.move(0.5, 0.5 + 0.13 * 0.8, 0.0, true);
            }
            assertEquals(0, check.violationCount());
            for (int i = 0; i < 6; i++) {
                f.move(0.5, 0.5 + 0.28, 0.0, true);
            }
            assertTrue(check.violationCount() >= 1);
        }

        @Test
        @DisplayName("full speed outside any slowing block never flags")
        void openGround() {
            Fixture f = new Fixture();
            f.ticks(25);
            NoWebCheck check = f.player.checks().get(NoWebCheck.class);
            for (int i = 0; i < 10; i++) {
                f.move(0.5, 0.78, 0.0, true);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("an unknown block in the box skips the packet")
        void unknownSkips() {
            Fixture f = webbed(COBWEB);
            NoWebCheck check = f.player.checks().get(NoWebCheck.class);
            assertEquals(NoWebCheck.COBWEB_FACTOR, check.stuckFactor(0.5, 64.0, 0.5));
            assertTrue(Double.isNaN(check.stuckFactor(40.5, 64.0, 40.5)), "no chunk there");
        }
    }

    @Nested
    @DisplayName("EntitySpeed")
    class EntitySpeed {

        private EntitySpeedCheck mounted(Fixture f, double speed) {
            EntitySpeedCheck check = f.player.checks().get(EntitySpeedCheck.class);
            f.player.vehicle().mount(42);
            check.onMountSpawn(42);
            check.onMountSpeed(42, speed);
            double x = 0.0;
            for (int i = 0; i <= EntitySpeedCheck.DEFAULT_GRACE_PACKETS + 1; i++) {
                check.onVehicleMove(x, 0.0);
                x += 0.4;
            }
            return check;
        }

        private void ride(EntitySpeedCheck check, int packets, double perPacket) {
            double x = 1000.0;
            check.onVehicleMove(x, 0.0);
            for (int i = 0; i < packets; i++) {
                x += perPacket;
                check.onVehicleMove(x, 0.0);
            }
        }

        @Test
        @DisplayName("a horse at its terminal speed never flags")
        void legitHorse() {
            Fixture f = new Fixture();
            EntitySpeedCheck check = mounted(f, 0.225);
            // the jump from the grace position to x=1000 is one big step: restart from a server correction
            check.onServerCorrection();
            ride(check, 100, 0.225 * EntitySpeedCheck.TERMINAL_FACTOR);
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("a sustained speed far above the attribute flags (average)")
        void averageFlags() {
            Fixture f = new Fixture();
            EntitySpeedCheck check = mounted(f, 0.1125);
            check.onServerCorrection();
            ride(check, 120, 0.8);
            assertTrue(check.violationCount() >= 1, "violations=" + check.violationCount());
        }

        @Test
        @DisplayName("single packets beyond terminal + jump impulse flag (peak)")
        void peakFlags() {
            Fixture f = new Fixture();
            EntitySpeedCheck check = mounted(f, 0.225);
            check.onServerCorrection();
            ride(check, 25, 1.5);
            assertTrue(check.violationCount() >= 1);
            assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.details().startsWith("peak")));
        }

        @Test
        @DisplayName("an unknown speed attribute or a non-horse vehicle is never judged")
        void unknownSpeed() {
            Fixture f = new Fixture();
            EntitySpeedCheck check = f.player.checks().get(EntitySpeedCheck.class);
            f.player.vehicle().mount(42);
            check.onMountSpawn(42);
            ride(check, 100, 3.0);
            f.player.vehicle().mount(77);
            ride(check, 100, 3.0);
            assertEquals(0, check.violationCount());
        }
    }

    @Nested
    @DisplayName("SafeWalk / Eagle")
    class SafeWalk {

        @Test
        @DisplayName("held at an edge with keys pushing over it and no sneak flags")
        void safeWalkFlags() {
            Fixture f = new Fixture();
            SafeWalkCheck check = f.player.checks().get(SafeWalkCheck.class);
            for (int i = 0; i < 20; i++) {
                check.onTick(false, true, false, true, 0.0, 0.05);
            }
            assertTrue(check.violationCount() >= 1);
        }

        @Test
        @DisplayName("sneaking, a wall, no input, motion or support left ahead never flag")
        void safeWalkLegit() {
            Fixture f = new Fixture();
            SafeWalkCheck check = f.player.checks().get(SafeWalkCheck.class);
            for (int i = 0; i < 20; i++) {
                check.onTick(true, true, false, true, 0.0, 0.05);
                check.onTick(false, true, true, true, 0.0, 0.05);
                check.onTick(false, true, false, false, 0.0, 0.05);
                check.onTick(false, true, false, true, 0.2, 0.05);
                check.onTick(false, true, false, true, 0.0, Double.POSITIVE_INFINITY);
            }
            assertEquals(0, check.violationCount());
            assertEquals(0.0, check.buffer());
        }

        private void tap(SafeWalkCheck check, double marginBefore) {
            check.onTick(false, true, false, true, 0.1, marginBefore);
            check.onTick(true, true, false, true, 0.0, marginBefore);
            check.onTick(false, true, false, true, 0.1, Double.POSITIVE_INFINITY);
        }

        @Test
        @DisplayName("eagle: sneak taps always at the last moment raise the buffer")
        void eagleFlags() {
            Fixture f = new Fixture();
            SafeWalkCheck check = f.player.checks().get(SafeWalkCheck.class);
            for (int i = 0; i < SafeWalkCheck.DEFAULT_EAGLE_SAMPLES * 3; i++) {
                tap(check, 0.05);
            }
            assertTrue(check.violationCount() >= 1);
        }

        @Test
        @DisplayName("eagle: taps with varying distance to the edge never flag")
        void eagleHuman() {
            Fixture f = new Fixture();
            SafeWalkCheck check = f.player.checks().get(SafeWalkCheck.class);
            double[] margins = {0.05, 0.3, 0.08, 0.2, 0.05, 0.45, 0.1, 0.25};
            for (int i = 0; i < 60; i++) {
                tap(check, margins[i % margins.length]);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("edge search: support ends where the footprint leaves the last block")
        void supportMargin() {
            Fixture f = new Fixture();
            for (int x = 1; x <= 3; x++) {
                for (int z = -2; z <= 3; z++) {
                    f.world.setBlock(new BlockPos(x, 63, z), VanillaBlocks.AIR);
                }
            }
            SafeWalkCheck check = f.player.checks().get(SafeWalkCheck.class);
            assertEquals(0.05, check.supportMargin(1.25, 64.0, 0.5, 1.0, 0.0), 1.0e-9);
            assertEquals(Double.POSITIVE_INFINITY, check.supportMargin(0.0, 64.0, 0.5, -1.0, 0.0));
            assertTrue(Double.isNaN(check.supportMargin(2.5, 64.0, 0.5, 1.0, 0.0)), "not supported at all");
        }
    }
}
