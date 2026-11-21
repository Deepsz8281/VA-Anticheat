package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockPos;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ElytraCheck prediction (ElytraFly / ElytraBoost)")
class ElytraPredictionTest {

    /** Flying towards +X (yaw -90) through known air x -10..400, y 40..160, z -3..3. */
    private static final class Fixture {
        final PlayerData player;
        final ElytraCheck check;
        double x = 0.5;
        double y = 150.0;
        double z = 0.5;
        double vx = 0.8;
        double vy = -0.1;
        double vz = 0.0;
        final double[] next = new double[3];

        Fixture() {
            SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
            TestContexts.Harness harness = TestContexts.builder().module(simulation)
                    .module(new MovementChecksModule(simulation)).build();
            player = harness.newPlayer();
            WorldMirror world = player.component(simulation.worldMirrorKey());
            for (int bx = -10; bx <= 400; bx++) {
                for (int bz = -3; bz <= 3; bz++) {
                    for (int by = 40; by <= 160; by++) {
                        world.setBlock(new BlockPos(bx, by, bz), VanillaBlocks.AIR);
                    }
                }
            }
            player.movement().applyPosition(x, y, z);
            player.movement().applyRotation(-90.0f, 10.0f);
            player.pose().gliding(true);
            check = player.checks().get(ElytraCheck.class);
        }

        /** One tick of vanilla glide physics with the given pitch. */
        void glide(float pitch) {
            GlidePhysics.next(vx, vy, vz, -90.0f, pitch, 0.08, next);
            move(next[0], next[1], next[2], pitch);
        }

        void move(double dx, double dy, double dz, float pitch) {
            player.onClientTick();
            double fromX = x;
            double fromY = y;
            double fromZ = z;
            x += dx;
            y += dy;
            z += dz;
            vx = dx;
            vy = dy;
            vz = dz;
            player.movement().applyPosition(x, y, z);
            player.movement().applyRotation(-90.0f, pitch);
            MovementUpdate update = player.movementUpdate();
            update.assign(fromX, fromY, fromZ, x, y, z, false, false, false, true, true, false, 1, 0L);
            player.checks().dispatchPosition(update);
        }

        /** Vanilla firework boost on top of the glide (FireworkRocketEntity#tick, look = pitch 0). */
        void boostedGlide() {
            GlidePhysics.next(vx, vy, vz, -90.0f, 0.0f, 0.08, next);
            double lookX = 1.0;
            next[0] += lookX * 0.1 + (lookX * 1.5 - next[0]) * 0.5;
            next[1] += (0.0 - next[1]) * 0.5;
            next[2] += -next[2] * 0.5;
            move(next[0], next[1], next[2], 0.0f);
        }
    }

    @Test
    @DisplayName("vanilla glide with changing pitch (dive and pull-up) never flags")
    void vanillaGlide() {
        Fixture f = new Fixture();
        for (int i = 0; i < 300; i++) {
            float pitch = (float) (25.0 * Math.sin(i / 20.0));
            f.glide(pitch);
        }
        assertEquals(0, f.check.violationCount());
    }

    @Test
    @DisplayName("ElytraFly (constant speed, tiny descent) flags")
    void elytraFlyFlags() {
        Fixture f = new Fixture();
        for (int i = 0; i < 10; i++) {
            f.glide(10.0f);
        }
        for (int i = 0; i < 40; i++) {
            f.move(1.2, -0.01, 0.0, 0.0f);
        }
        assertTrue(f.check.violationCount() >= 1, "violations=" + f.check.violationCount());
    }

    @Test
    @DisplayName("ElytraBoost (client-side rocket, nothing spawned by the server) flags")
    void clientBoostFlags() {
        Fixture f = new Fixture();
        for (int i = 0; i < 10; i++) {
            f.glide(10.0f);
        }
        for (int i = 0; i < 30; i++) {
            f.boostedGlide();
        }
        assertTrue(f.check.violationCount() >= 1, "violations=" + f.check.violationCount());
    }

    @Test
    @DisplayName("a rocket the server spawned next to the player is accepted until shortly after it ends")
    void realRocketIsLegit() {
        Fixture f = new Fixture();
        for (int i = 0; i < 10; i++) {
            f.glide(10.0f);
        }
        f.check.onFireworkSpawn(4242, f.x, f.y, f.z);
        for (int i = 0; i < 30; i++) {
            f.boostedGlide();
        }
        f.check.onEntityDestroyed(4242);
        for (int i = 0; i < 200; i++) {
            f.glide(10.0f);
        }
        assertEquals(0, f.check.violationCount());
    }

    @Test
    @DisplayName("a firework spawned far away is not the player's rocket")
    void farRocketIgnored() {
        Fixture f = new Fixture();
        for (int i = 0; i < 10; i++) {
            f.glide(10.0f);
        }
        f.check.onFireworkSpawn(4243, f.x + 30.0, f.y, f.z);
        for (int i = 0; i < 30; i++) {
            f.boostedGlide();
        }
        assertTrue(f.check.violationCount() >= 1);
    }

    @Test
    @DisplayName("sending item-use packets does not excuse a client-side boost")
    void usePacketsDoNotExcuse() {
        Fixture f = new Fixture();
        for (int i = 0; i < 10; i++) {
            f.glide(10.0f);
        }
        for (int i = 0; i < 60; i++) {
            if (i % 20 == 0) {
                f.player.interaction().assignUse(
                        com.github.retrooper.packetevents.protocol.player.InteractionHand.MAIN_HAND, 0, 0L);
                f.player.checks().dispatchInteraction(f.player.interaction());
            }
            f.boostedGlide();
        }
        assertTrue(f.check.violationCount() >= 1);
    }
}
