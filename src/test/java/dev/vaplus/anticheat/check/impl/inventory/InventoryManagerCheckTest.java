package dev.vaplus.anticheat.check.impl.inventory;

import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("InventoryManager check")
class InventoryManagerCheckTest {

    private PlayerData player;

    private InventoryManagerCheck check() {
        player = TestContexts.builder().module(new InventoryChecksModule()).build().newPlayer();
        return player.checks().get(InventoryManagerCheck.class);
    }

    private void ticks(int count) {
        for (int i = 0; i < count; i++) {
            player.onClientTick();
        }
    }

    @Test
    @DisplayName("registered in the inventory module")
    void registered() {
        assertTrue(List.of(InventoryChecksModule.descriptors()).contains(InventoryManagerCheck.DESCRIPTOR));
    }

    @Test
    @DisplayName("several sorting clicks per tick for several ticks flag (burst)")
    void burst() {
        InventoryManagerCheck check = check();
        for (int round = 0; round < 2; round++) {
            for (int t = 0; t < InventoryManagerCheck.DEFAULT_BURST_TICKS; t++) {
                clicks(check, InventoryManagerCheck.DEFAULT_MAX_CLICKS_PER_TICK + 1);
                ticks(1);
            }
            ticks(40);
        }
        assertEquals(0, check.violationCount(), "buffer limit 2");
        for (int t = 0; t < InventoryManagerCheck.DEFAULT_BURST_TICKS; t++) {
            clicks(check, InventoryManagerCheck.DEFAULT_MAX_CLICKS_PER_TICK);
            ticks(1);
        }
        assertEquals(1, check.violationCount());
    }

    private static void clicks(InventoryManagerCheck check, int count) {
        for (int i = 0; i < count; i++) {
            check.onClick();
        }
    }

    @Test
    @DisplayName("vanilla shift-double-click (many quick moves in one tick) and fast drags never flag")
    void shiftDoubleClick() {
        InventoryManagerCheck check = check();
        for (int i = 0; i < 30; i++) {
            clicks(check, 27);
            ticks(1);
            clicks(check, 3);
            ticks(1 + i % 4);
        }
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("a click every 2 ticks exactly is a machine (cadence)")
    void cadence() {
        InventoryManagerCheck check = check();
        for (int i = 0; i < 40; i++) {
            check.onClick();
            ticks(2);
        }
        assertTrue(check.violationCount() >= 1);
    }

    @Test
    @DisplayName("human shift-clicking with uneven gaps never flags")
    void human() {
        InventoryManagerCheck check = check();
        Random random = new Random(7);
        for (int i = 0; i < 200; i++) {
            check.onClick();
            ticks(1 + random.nextInt(5));
        }
        assertEquals(0, check.violationCount());
    }
}
