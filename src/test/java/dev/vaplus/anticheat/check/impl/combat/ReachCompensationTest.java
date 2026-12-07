package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.protocol.player.GameMode;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Attacker at (0.5, 64, 0.5); a target at z = 0.8 + d has its box front face d blocks away. */
@DisplayName("Reach with lag compensation")
class ReachCompensationTest {

    private static final int TARGET = 9;

    private static final class Fixture {
        final PlayerData player;
        final NearbyPlayers tracked;
        final ReachCheck reach;

        Fixture(long rttMillis) {
            SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
            VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
            TestContexts.Harness harness = TestContexts.builder().module(simulation).module(visibility)
                    .module(new CombatChecksModule(simulation, visibility)).build();
            player = harness.newPlayer();
            player.enableTickEndMode();
            player.movement().applyPosition(0.5, 64.0, 0.5);
            player.movement().applyRotation(0f, 0f);
            tracked = player.component(visibility.nearbyKey());
            reach = player.checks().get(ReachCheck.class);
            reach.rttOverrideMillis = rttMillis;
        }

        void placeTarget(double distance) {
            if (tracked.indexOf(TARGET) < 0) {
                tracked.spawn(TARGET, 0.5, 64.0, 0.8 + distance);
            } else {
                tracked.moveTo(TARGET, 0.5, 64.0, 0.8 + distance);
            }
        }

        void attack() {
            EntityAttack attack = new EntityAttack();
            attack.assign(TARGET, EntityAttack.Kind.ATTACK, false, 0, 0, 0, 0L);
            player.checks().dispatchAttack(attack);
        }

        void tick() {
            player.onClientTick();
        }

        /** Target stands at {@code distance}; one attack every 10 ticks after a first hit starts the history. */
        void hitStanding(double distance, int attacks) {
            placeTarget(distance);
            attack();
            tick();
            for (int i = 0; i < attacks; i++) {
                for (int t = 0; t < 9; t++) {
                    tick();
                }
                attack();
                tick();
            }
        }
    }

    @Test
    @DisplayName("3.2 reach flags (the old fixed 3.1 + 0.1 limit let it through)")
    void smallReachFlags() {
        Fixture f = new Fixture(50);
        f.hitStanding(3.2, 4);
        assertTrue(f.reach.lastCompensated());
        assertEquals(3.2, f.reach.lastDistance(), 1.0e-9);
        assertTrue(f.reach.violationCount() >= 1);
    }

    @Test
    @DisplayName("hits at 2.95 never flag")
    void legitReach() {
        Fixture f = new Fixture(50);
        f.hitStanding(2.95, 20);
        assertEquals(0, f.reach.violationCount());
    }

    @Test
    @DisplayName("a target that just ran away is judged where the lagging client still saw it")
    void lagCompensation() {
        Fixture f = new Fixture(150);
        f.placeTarget(2.8);
        f.attack();
        f.tick();
        for (int round = 0; round < 10; round++) {
            for (int t = 0; t < 10; t++) {
                f.placeTarget(2.8);
                f.tick();
            }
            // The target sprints away; the client (150 ms behind) still sees it at 2.8 when it attacks.
            f.placeTarget(3.1);
            f.tick();
            f.placeTarget(3.4);
            f.attack();
            f.tick();
        }
        assertEquals(0, f.reach.violationCount());
        assertTrue(f.reach.lastDistance() <= 3.0, "distance=" + f.reach.lastDistance());
    }

    @Test
    @DisplayName("creative players may reach farther")
    void creative() {
        Fixture f = new Fixture(50);
        f.player.abilities().applyGameMode(GameMode.CREATIVE);
        f.hitStanding(4.5, 6);
        assertEquals(0, f.reach.violationCount());
    }

    @Test
    @DisplayName("the first hit on a target uses the uncompensated fallback")
    void firstHitFallback() {
        Fixture f = new Fixture(50);
        f.placeTarget(3.0);
        f.attack();
        f.tick();
        assertFalse(f.reach.lastCompensated());
        assertEquals(0, f.reach.violationCount());
    }

    @Test
    @DisplayName("bypass: held marker answers (huge lag) no longer switch Reach off: 4.5 reach flags")
    void heldMarkersStillJudged() {
        Fixture f = new Fixture(5_000);
        f.hitStanding(4.5, 8);
        assertTrue(f.reach.violationCount() >= 1);
    }

    @Test
    @DisplayName("huge lag with 3.4 reach (within the held-lag tolerance) never flags")
    void heldLagTolerance() {
        Fixture f = new Fixture(5_000);
        f.hitStanding(3.4, 20);
        assertEquals(0, f.reach.violationCount());
    }
}
