package dev.vaplus.anticheat.check.impl.inventory;

import dev.vaplus.anticheat.check.impl.packet.PacketChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.RecordingDebugSink;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AutoToolCheck (hotbar switches timed by attacks and digging)")
class AutoToolCheckTest {

    private static final class Fixture {
        final RecordingDebugSink debug = new RecordingDebugSink("autotool");
        final TestContexts.Harness harness = TestContexts.builder().module(new PacketChecksModule()).debug(debug).build();
        final PlayerData player = harness.newPlayer();
        final AutoToolCheck check;

        Fixture() {
            player.enableTickEndMode();
            check = player.checks().get(AutoToolCheck.class);
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                player.onClientTick();
            }
        }
    }

    @Test
    @DisplayName("a verified switch, attack and return to the original slot flags after a repeat")
    void swapBack() {
        Fixture f = new Fixture();
        f.check.onSlot(0);
        f.ticks(1);
        for (int i = 0; i < 3; i++) {
            f.check.onSlot(3);
            f.check.onAction("attack");
            f.check.onSlot(0);
            f.ticks(10);
        }
        assertTrue(f.check.violationCount() >= 1);
        assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == f.check && a.details().startsWith("swap-back")));
    }

    @Test
    @DisplayName("a real player's repeated slot change and dig in one tick is debug only")
    void sameTick() {
        Fixture f = new Fixture();
        for (int i = 0; i < AutoToolCheck.DEFAULT_SAME_TICK_SAMPLES * 3; i++) {
            f.check.onSlot(i % 2 == 0 ? 1 : 2);
            f.check.onAction("dig");
            f.ticks(20);
        }
        assertEquals(0, f.check.violationCount());
        assertEquals(0.0, f.check.buffer());
        assertTrue(f.debug.saw("same-tick (diagnostic only)"));
    }

    @Test
    void aSlotAfterTheAttackIsNotASwapBack() {
        Fixture f = new Fixture();
        for (int i = 0; i < 15; i++) {
            f.check.onAction("attack");
            f.check.onSlot(i % 9);
            f.ticks(1);
        }
        assertEquals(0.0, f.check.buffer());
        assertEquals(0, f.check.violationCount());
    }

    @Test
    void aServerSlotOverrideBreaksThePatternAndClearsItsEvidence() {
        Fixture f = new Fixture();
        f.check.onSlot(0);
        f.ticks(1);
        f.check.onSlot(2);
        f.check.onAction("dig");
        f.check.onSlot(0);
        assertEquals(1.0, f.check.buffer());
        f.ticks(1);
        f.check.onSlot(3);
        f.check.onAction("attack");
        f.check.onServerSlotChange();
        f.check.onSlot(0);
        assertEquals(0.0, f.check.buffer());
        f.harness.time.advance(1, TimeUnit.SECONDS);
        f.ticks(1);
        // The slot before the new switch wasn't reported after the override.
        f.check.onSlot(3);
        f.check.onAction("attack");
        f.check.onSlot(0);
        assertEquals(0.0, f.check.buffer());
    }

    @Test
    @DisplayName("switching a few ticks before acting, and occasional same-tick hits, never flag")
    void human() {
        Fixture f = new Fixture();
        for (int i = 0; i < 100; i++) {
            f.check.onSlot(i % 9);
            if (i % 3 == 0) {
                f.check.onAction("attack");
                f.ticks(10);
            } else {
                f.ticks(2 + i % 4);
                f.check.onAction("dig");
                f.ticks(10);
            }
        }
        assertEquals(0, f.check.violationCount());
    }

    @Test
    @DisplayName("clients without tick-end packets are not judged")
    void legacyClient() {
        TestContexts.Harness harness = TestContexts.builder().module(new PacketChecksModule()).build();
        AutoToolCheck check = harness.newPlayer().checks().get(AutoToolCheck.class);
        for (int i = 0; i < 10; i++) {
            check.onAction("attack");
            check.onSlot(4);
        }
        assertEquals(0, check.violationCount());
    }
}
