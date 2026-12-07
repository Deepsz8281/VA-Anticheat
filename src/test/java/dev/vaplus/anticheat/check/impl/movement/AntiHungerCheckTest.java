package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("AntiHunger check")
class AntiHungerCheckTest {

    /** Vanilla ground walking terminal speed for movement speed 0.1. */
    private static final double WALK = 0.1 * AntiHungerCheck.WALK_TERMINAL;
    private static final double SPRINT = WALK * 1.3;

    private static AntiHungerCheck check() {
        return new AntiHungerCheck(TestContexts.builder().build().newPlayer(), null, null);
    }

    @Test
    @DisplayName("sprint speed on the ground without a sprint packet flags after ground-ticks")
    void sprintWithoutPacket() {
        AntiHungerCheck check = check();
        for (int i = 0; i < AntiHungerCheck.DEFAULT_GROUND_TICKS * 4; i++) {
            check.onGroundMove(true, SPRINT, 0.1);
        }
        assertEquals(1, check.violationCount(), "buffer limit 3: the fourth run flags");
    }

    @Test
    @DisplayName("walking speed, air moves and short bursts never flag")
    void legit() {
        AntiHungerCheck check = check();
        for (int i = 0; i < 200; i++) {
            check.onGroundMove(true, WALK, 0.1);
        }
        for (int i = 0; i < 200; i++) {
            // momentum of a stopped sprint decays within a few ticks
            check.onGroundMove(i % 5 != 0, i % 5 < 3 ? SPRINT : WALK, 0.1);
        }
        assertEquals(0, check.violationCount());
    }
}
