package dev.vaplus.anticheat.check.impl.inventory;

import dev.vaplus.anticheat.check.impl.packet.PacketChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AutoToolCheck (hotbar switches timed by attacks and digging)")
class AutoToolCheckTest {

    private static final class Fixture {
        final TestContexts.Harness harness = TestContexts.builder().module(new PacketChecksModule()).build();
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
    @DisplayName("switch, attack and switch back in one tick flags (swap-back)")
    void swapBack() {
        Fixture f = new Fixture();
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
    @DisplayName("a switch in the tick of every dig start, many times in a row, flags (same-tick)")
    void sameTick() {
        Fixture f = new Fixture();
        for (int i = 0; i < AutoToolCheck.DEFAULT_SAME_TICK_SAMPLES * 3; i++) {
            f.check.onSlot(i % 2 == 0 ? 1 : 2);
            f.check.onAction("dig");
            f.ticks(20);
        }
        assertTrue(f.check.violationCount() >= 1);
        assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == f.check && a.details().startsWith("same-tick")));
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
