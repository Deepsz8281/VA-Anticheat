package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.movement.LookChange;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Meteor-style rotating KillAura: the rotation is computed towards the target (so the plain angle
 * test passes) and attacks fire on the first tick the cooldown is full. Both must show up as
 * Killaura, not only as Aim.
 */
@DisplayName("Killaura against rotating auras (rotation-lock, cooldown-timing)")
class RotatingAuraTest {

    private static final int TARGET = 77;
    private static final double FEET_Y = 64.0;

    private static final class Fixture {
        final PlayerData player;
        final NearbyPlayers tracked;
        final KillauraCheck killaura;
        float yaw;
        float pitch;
        double targetX = 0.5;
        double targetZ = 3.5;

        Fixture() {
            SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
            VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
            TestContexts.Harness harness = TestContexts.builder().module(simulation).module(visibility)
                    .module(new CombatChecksModule(simulation, visibility)).build();
            player = harness.newPlayer();
            player.enableTickEndMode();
            player.movement().applyPosition(0.5, FEET_Y, 0.5);
            player.movement().applyRotation(0f, 0f);
            player.attributes().setBase(AttributeState.ATTACK_SPEED, 1.6);
            tracked = player.component(visibility.nearbyKey());
            tracked.spawn(TARGET, targetX, FEET_Y, targetZ);
            killaura = player.checks().get(KillauraCheck.class);
        }

        /** The target strafes on a circle of radius 3 around the attacker. */
        void moveTarget(int tick) {
            double angle = tick * 0.05;
            targetX = 0.5 + Math.sin(angle) * 3.0;
            targetZ = 0.5 + Math.cos(angle) * 3.0;
            tracked.moveTo(TARGET, targetX, FEET_Y, targetZ);
        }

        /** Rotation towards the target's body centre plus an error (degrees). */
        void aim(double yawError, double pitchError) {
            double dx = targetX - 0.5;
            double dz = targetZ - 0.5;
            double dy = FEET_Y + 0.9 - (FEET_Y + 1.62);
            float toYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0 + yawError);
            float toPitch = (float) (-Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz))) + pitchError);
            LookChange change = new LookChange();
            change.assign(yaw, pitch, toYaw, toPitch, false, 0L);
            yaw = toYaw;
            pitch = toPitch;
            player.movement().applyRotation(toYaw, toPitch);
            player.checks().dispatchRotation(change);
        }

        void attack() {
            EntityAttack attack = new EntityAttack();
            attack.assign(TARGET, EntityAttack.Kind.ATTACK, false, 0, 0, 0, 0L);
            player.checks().dispatchAttack(attack);
            killaura.onSwing();
            killaura.onCooldownReset();
        }

        void tick() {
            player.onClientTick();
        }
    }

    /** Runs {@code ticks} ticks; attacks when {@code attackAt} says so, aiming with the given error. */
    private static void fight(Fixture f, int ticks, java.util.function.IntPredicate attackAt,
                              java.util.function.Supplier<double[]> error) {
        for (int t = 1; t <= ticks; t++) {
            f.moveTarget(t);
            double[] e = error.get();
            f.aim(e[0], e[1]);
            if (attackAt.test(t)) {
                f.attack();
            }
            f.tick();
        }
    }

    @Test
    @DisplayName("an aura aiming exactly at the target flags as Killaura (rotation-lock)")
    void exactAimFlags() {
        Fixture f = new Fixture();
        Random random = new Random(1);
        // Irregular attack timing, so only rotation-lock can fire.
        int[] next = {3};
        fight(f, 400, t -> {
            if (t >= next[0]) {
                next[0] = t + 13 + random.nextInt(9);
                return true;
            }
            return false;
        }, () -> new double[]{0.0, 0.0});
        assertTrue(f.killaura.violationCount() >= 1, "violations=" + f.killaura.violationCount());
    }

    @Test
    @DisplayName("a human crosshair (degrees of error, random timing) never flags")
    void humanAimIsLegit() {
        Fixture f = new Fixture();
        Random random = new Random(2);
        int[] next = {3};
        fight(f, 4000, t -> {
            if (t >= next[0]) {
                next[0] = t + 12 + random.nextInt(10);
                return true;
            }
            return false;
        }, () -> new double[]{(random.nextDouble() - 0.5) * 10.0, (random.nextDouble() - 0.5) * 12.0});
        assertEquals(0, f.killaura.violationCount());
    }

    @Test
    @DisplayName("attacks exactly on the first full-cooldown tick flag (cooldown-timing)")
    void perfectCooldownFlags() {
        Fixture f = new Fixture();
        Random random = new Random(3);
        int cooldown = f.killaura.cooldownTicks();
        assertEquals(12, cooldown, "sword: 20 / 1.6 = 12.5 ticks, ready after 12");
        fight(f, 600, t -> t % cooldown == 0,
                () -> new double[]{(random.nextDouble() - 0.5) * 10.0, (random.nextDouble() - 0.5) * 12.0});
        assertTrue(f.killaura.violationCount() >= 1, "violations=" + f.killaura.violationCount());
    }

    @Test
    @DisplayName("fists and fast weapons are not timed")
    void fastWeaponsNotTimed() {
        Fixture f = new Fixture();
        f.player.attributes().setBase(AttributeState.ATTACK_SPEED, 4.0);
        assertEquals(-1, f.killaura.cooldownTicks());
    }

    @Test
    @DisplayName("a Meteor-style aura (exact aim, perfect cooldown) flags quickly")
    void meteorAura() {
        Fixture f = new Fixture();
        fight(f, 300, t -> t % 12 == 0, () -> new double[]{0.0, 0.0});
        assertTrue(f.killaura.violationCount() >= 1, "violations=" + f.killaura.violationCount());
    }
}
