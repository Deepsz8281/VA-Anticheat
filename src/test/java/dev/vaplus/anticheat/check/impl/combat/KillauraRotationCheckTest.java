package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.exception.PacketProcessException;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.diagnostics.RotationTrace;
import dev.vaplus.anticheat.diagnostics.RotationTrace.CenterLook;
import dev.vaplus.anticheat.diagnostics.RotationTrace.Status;
import dev.vaplus.anticheat.pipeline.MovementProcessor;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.FakePacketEvents;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.testutil.TestContexts.Harness;
import dev.vaplus.anticheat.violation.ActionThreshold;
import dev.vaplus.anticheat.violation.ViolationAction;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KillauraRotationCheckTest {

    private static final ServerVersion SERVER = ServerVersion.V_1_21_8;
    private static final int TARGET = 21;
    private static final int OTHER_TARGET = 22;

    private record Fixture(Harness harness, PlayerData player, List<RotationTrace> traces, MovementProcessor movement) {
        void configure(String name, boolean shadow) {
            harness.applySettings(player, desc -> new CheckSettings(true, 0, 0, 0, 0, 1, 1,
                    List.of(new ActionThreshold(1, 0, List.of(new ViolationAction.Kick(null)))),
                    new CheckOptions(Map.of("log-only", shadow, "capture-player", name))));
        }

        void start() {
            configure("sTeVe", true);
            player.enableTickEndMode();
            tick(); // establish the first explicit boundary
        }

        void tick() {
            tick(50);
        }

        void tick(long millis) {
            harness.time.advanceMillis(millis);
            player.onClientTick();
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                tick();
            }
        }

        void look(float yaw, float pitch) {
            movement.process(player, false, 0, 0, 0, true, yaw, pitch, true, false);
        }

        void attack(int target) {
            player.entityAttack().assign(target, EntityAttack.Kind.ATTACK, false, 0, 0, 0, harness.time.nanoTime());
            player.checks().dispatchAttack(player.entityAttack());
        }

        KillauraRotationCheck check() {
            return player.checks().get(KillauraRotationCheck.class);
        }
    }

    private static Fixture fixture() {
        SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
        VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
        List<RotationTrace> traces = new ArrayList<>();
        Harness harness = TestContexts.builder().module(simulation).module(visibility)
                .check(KillauraRotationCheck.DESCRIPTOR,
                        player -> new KillauraRotationCheck(player, visibility.nearbyKey(), traces::add)).build();
        PlayerData player = harness.newPlayer();
        player.movement().applyPosition(0, 64, 0);
        player.movement().applyRotation(0, 0);
        var tracked = player.component(visibility.nearbyKey());
        tracked.spawn(TARGET, 0, 64, 3);
        tracked.spawn(OTHER_TARGET, 2, 64, 3);
        return new Fixture(harness, player, traces, new MovementProcessor(List.of()));
    }

    @Test
    void capturesOnlyTheOptedInAccountAndNeverFlags() {
        Fixture f = fixture();
        assertFalse(f.check().enabled());
        f.player.enableTickEndMode();
        for (String name : List.of("", "other")) {
            f.configure(name, true);
            f.ticks(4);
            f.attack(TARGET);
            f.ticks(5);
        }
        f.configure("Steve", false);
        f.ticks(4);
        f.attack(TARGET);
        f.ticks(5);
        assertTrue(f.traces.isEmpty());

        f.start();
        f.ticks(3);
        f.attack(TARGET);
        f.ticks(4);
        assertEquals(1, f.traces.size());
        assertEquals(Status.COMPLETE, f.traces.getFirst().status());
        assertEquals(0, f.check().violationCount());
        assertTrue(f.harness.alerts.alerts().isEmpty());
        assertTrue(f.harness.punishments.kicks().isEmpty());
        assertTrue(f.harness.setbacks.requests().isEmpty());
        assertFalse(f.player.combatMitigated(f.harness.time.nanoTime()));
    }

    @Test
    void capturesSignedLookDeltasInOrderWithoutFillingPositionOnlyTicks() {
        Fixture f = fixture();
        f.start();
        f.look(-4, 2);
        f.tick();
        f.movement.process(f.player, true, 0, 64, 0.1, false, 0, 0, true, false);
        f.tick();
        f.look(-2, 3);
        f.tick();
        f.attack(TARGET);
        f.look(1, 1);
        f.tick();
        f.look(1, 1); // an actual zero-delta look packet is not missing data
        f.ticks(2);
        assertTrue(f.traces.isEmpty(), "must wait for the third following tick to close");
        f.look(2, 4);
        f.tick();

        RotationTrace trace = f.traces.getFirst();
        assertEquals(Status.COMPLETE, trace.status());
        assertEquals(CenterLook.AFTER_ATTACK, trace.centerLook());
        assertEquals(0.0, trace.yawMiss());
        assertEquals(List.of(new RotationTrace.Look(-3, -4, 2), new RotationTrace.Look(-1, 2, 1),
                new RotationTrace.Look(0, 3, -2), new RotationTrace.Look(1, 0, 0), new RotationTrace.Look(3, 1, 3)),
                trace.looks());
    }

    @Test
    void movementTickFallbackIsDiagnosticAndNotAssumedToProvideLooks() {
        Fixture f = fixture();
        f.configure("Steve", true);
        f.look(1, 0);
        f.attack(TARGET);
        f.attack(TARGET);
        assertEquals(1, f.traces.size());
        assertEquals(Status.NO_TICK_END, f.traces.getFirst().status());
        assertTrue(f.traces.getFirst().looks().isEmpty());
    }

    @Test
    void ambiguousLooksAttacksTargetSwitchesAndTimingAreNeverUsable() {
        for (Status issue : List.of(Status.MULTIPLE_LOOKS, Status.MULTIPLE_ATTACKS, Status.TARGET_SWITCH, Status.TIMING_GAP)) {
            Fixture f = fixture();
            f.start();
            f.ticks(3);
            f.attack(TARGET);
            if (issue == Status.MULTIPLE_LOOKS) {
                f.look(1, 1);
                f.look(2, 2);
            } else if (issue == Status.MULTIPLE_ATTACKS) {
                f.attack(TARGET);
            }
            f.tick(issue == Status.TIMING_GAP ? 220 : 50);
            if (issue == Status.TARGET_SWITCH) {
                f.attack(OTHER_TARGET);
            }
            f.ticks(3);
            assertEquals(issue, f.traces.getFirst().status());
            assertTrue(f.traces.getFirst().looks().isEmpty());
        }
    }

    @Test
    void pendingWindowDoesNotSurviveTeleportVehicleOrReload() {
        Fixture f = fixture();
        f.start();
        f.ticks(3);
        f.attack(TARGET);
        f.player.lookChange().assign(0, 0, 2, 3, true, f.harness.time.nanoTime());
        f.player.checks().dispatchRotation(f.player.lookChange());
        f.ticks(8);
        assertTrue(f.traces.isEmpty());

        f.attack(TARGET);
        f.player.vehicle().mount(100);
        f.tick();
        f.player.vehicle().dismount();
        f.ticks(8);
        assertTrue(f.traces.isEmpty());

        f.attack(TARGET);
        f.ticks(4);
        f.attack(TARGET); // pending when configuration decides to start a fresh file
        f.configure("Steve", true);
        f.ticks(4);
        assertEquals(1, f.traces.size());
        f.attack(TARGET);
        f.ticks(4);
        assertEquals(2, f.traces.size());
        assertNotEquals(f.traces.get(0).session(), f.traces.get(1).session());
    }

    @Test
    void outgoingRotationCorrectionDiscardsPendingWindowAndFirstFollowingLook() throws PacketProcessException {
        FakePacketEvents.install(SERVER);
        try {
            Fixture f = fixture();
            f.start();
            f.ticks(3);
            f.attack(TARGET);
            f.tick();
            User user = new User(null, ConnectionState.PLAY, SERVER.toClientVersion(),
                    new UserProfile(f.player.uuid(), f.player.name()));
            PacketSendEvent correction = new RotationCorrection(user);
            f.player.checks().dispatchSend(correction);
            f.ticks(4);
            assertFalse(correction.isCancelled());
            assertTrue(f.traces.isEmpty());

            f.look(7, 3);
            f.attack(TARGET);
            f.ticks(4);
            assertEquals(Status.UNSAFE_LOOK, f.traces.getFirst().status());
            assertTrue(f.traces.getFirst().looks().isEmpty());

            f.look(4, 1);
            f.attack(TARGET);
            f.ticks(4);
            assertEquals(Status.COMPLETE, f.traces.getLast().status());
            assertEquals(CenterLook.BEFORE_ATTACK, f.traces.getLast().centerLook());
        } finally {
            FakePacketEvents.uninstall();
        }
    }

    @Test
    void ignoresAnUnknownTargetAndAPlayerWithBypass() {
        Fixture f = fixture();
        f.start();
        f.ticks(4);
        f.attack(300);
        f.ticks(4);
        f.player.updateBypass(true);
        f.attack(TARGET);
        f.ticks(4);
        f.player.updateBypass(false);
        f.ticks(4);
        assertTrue(f.traces.isEmpty());
    }

    private static final class RotationCorrection extends PacketSendEvent {
        RotationCorrection(User user) throws PacketProcessException {
            super(0, PacketType.Play.Server.PLAYER_ROTATION, SERVER, null, user, null, null);
        }
    }
}
