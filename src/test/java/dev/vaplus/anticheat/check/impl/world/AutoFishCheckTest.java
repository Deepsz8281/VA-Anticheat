package dev.vaplus.anticheat.check.impl.world;

import dev.vaplus.anticheat.check.impl.packet.PacketChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.RecordingTransport;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AutoFishCheck (reaction time from the bite to the reel-in)")
class AutoFishCheckTest {

    private static final class Fixture {
        final TestContexts.Harness harness = TestContexts.builder().module(new PacketChecksModule()).build();
        final PlayerData player = harness.newPlayer();
        final RecordingTransport transport = harness.lastTransport();
        final AutoFishCheck check = player.checks().get(AutoFishCheck.class);
        int acked;
        int bobber = 100;

        Fixture() {
            check.onJoin(7);
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                player.onClientTick();
            }
        }

        /** Casts, waits, gets a bite that the client processes, reels in after {@code reaction} ticks. */
        void catchFish(int reaction) {
            check.onBobberSpawn(++bobber, 7);
            ticks(100);
            List<Runnable> afterSend = new ArrayList<>();
            check.onBiting(true, afterSend);
            afterSend.forEach(Runnable::run);
            List<Integer> ids = transport.markerIds();
            for (; acked < ids.size(); acked++) {
                player.acks().onPong(ids.get(acked));
            }
            ticks(reaction);
            check.onReelIn();
            check.onBobberGone();
        }
    }

    @Test
    @DisplayName("reeling in within a tick of every bite flags (fast)")
    void fast() {
        Fixture f = new Fixture();
        for (int i = 0; i < AutoFishCheck.DEFAULT_FAST_SAMPLES * 2; i++) {
            f.catchFish(0);
        }
        // reaction 0 every time is also constant: both signals fire
        assertTrue(f.check.violationCount() >= 1);
        assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == f.check && a.details().startsWith("fast")));
    }

    @Test
    @DisplayName("the same delay on every catch flags (constant)")
    void constant() {
        Fixture f = new Fixture();
        for (int i = 0; i < AutoFishCheck.DEFAULT_CONSTANT_SAMPLES * 2; i++) {
            f.catchFish(6);
        }
        assertEquals(1, f.check.violationCount());
        assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == f.check && a.details().startsWith("constant")));
    }

    @Test
    @DisplayName("human reactions, other players' bobbers and reel-ins without a bite never flag")
    void human() {
        Fixture f = new Fixture();
        int[] reactions = {5, 9, 6, 12, 4, 8, 7, 15, 5, 10};
        for (int i = 0; i < 40; i++) {
            f.catchFish(reactions[i % reactions.length]);
        }
        f.check.onBobberSpawn(500, 8);
        for (int i = 0; i < 20; i++) {
            f.check.onReelIn();
        }
        assertEquals(0, f.check.violationCount());
    }

    @Test
    @DisplayName("a bite that ended (fish escaped) before the reel-in is no sample")
    void escaped() {
        Fixture f = new Fixture();
        for (int i = 0; i < 20; i++) {
            f.check.onBobberSpawn(200 + i, 7);
            List<Runnable> afterSend = new ArrayList<>();
            f.check.onBiting(true, afterSend);
            afterSend.forEach(Runnable::run);
            for (int id : f.transport.markerIds()) {
                f.player.acks().onPong(id);
            }
            f.check.onBiting(false, new ArrayList<>());
            f.check.onReelIn();
        }
        assertEquals(0, f.check.violationCount());
    }
}
