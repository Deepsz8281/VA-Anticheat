package dev.vaplus.anticheat.check.impl.world;

import dev.vaplus.anticheat.player.state.AttributeState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("FreecamPatternCheck (frozen head and body)")
class FreecamPatternCheckTest {

    private static void holdForward(FreecamBaitFixture f, boolean shift) {
        f.player.pose().applyInput(true, false, false, false, false, shift, false, f.player.clientTicks());
    }

    private static void turn(FreecamBaitFixture f, float yaw) {
        float fromYaw = f.player.movement().yaw();
        float fromPitch = f.player.movement().pitch();
        f.player.movement().applyRotation(yaw, fromPitch);
        f.player.lookChange().assign(fromYaw, fromPitch, yaw, fromPitch, false, 0L);
        f.player.checks().dispatchRotation(f.player.lookChange());
    }

    @Test
    @DisplayName("movement keys held while the body stands still flag after three windows")
    void ghostInputFlags() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        holdForward(f, false);
        f.ticks(FreecamPatternCheck.DEFAULT_GHOST_INPUT_TICKS * 2 + 2);
        assertEquals(0, f.pattern().violationCount(), "buffer limit 2.0");
        f.ticks(FreecamPatternCheck.DEFAULT_GHOST_INPUT_TICKS);
        assertEquals(1, f.pattern().violationCount());
        assertTrue(f.bait().active(), "ghost input also places a bait");
    }

    @Test
    @DisplayName("sneaking, walking into a wall or a frozen walk speed never flag")
    void ghostInputExceptions() {
        FreecamBaitFixture sneaking = new FreecamBaitFixture(true);
        holdForward(sneaking, true);
        sneaking.ticks(200);
        assertEquals(0, sneaking.pattern().violationCount());

        FreecamBaitFixture wall = new FreecamBaitFixture(true);
        holdForward(wall, false);
        wall.player.movement().applyFlags(true, true);
        wall.ticks(200);
        assertEquals(0, wall.pattern().violationCount());

        FreecamBaitFixture frozen = new FreecamBaitFixture(true);
        holdForward(frozen, false);
        frozen.player.attributes().setBase(AttributeState.MOVEMENT_SPEED, 0.0);
        frozen.ticks(200);
        assertEquals(0, frozen.pattern().violationCount());
    }

    @Test
    @DisplayName("walking with the keys held resets the window")
    void walkingIsQuiet() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        holdForward(f, false);
        for (int i = 0; i < 300; i++) {
            f.moveTo(0.5, 64.0, 0.5 + i * 0.2);
            f.ticks(1);
        }
        assertEquals(0, f.pattern().violationCount());
        assertFalse(f.bait().active());
    }

    @Test
    @DisplayName("activity during a frozen phase places a bait but never flags")
    void activityBaits() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        f.ticks(FreecamPatternCheck.DEFAULT_MIN_FROZEN_TICKS);
        f.pattern().onActivity();
        f.pattern().onActivity();
        f.ticks(1);
        assertTrue(f.bait().active());
        assertEquals(0, f.pattern().violationCount());
    }

    @Test
    @DisplayName("a long idle freeze places a bait; turning the head resets the phase")
    void idleAndReset() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        f.ticks(FreecamPatternCheck.DEFAULT_IDLE_BAIT_TICKS - 10);
        turn(f, 5.0f);
        assertEquals(0, f.pattern().frozenTicks());
        f.ticks(20);
        assertFalse(f.bait().active(), "phase restarted");
        f.ticks(FreecamPatternCheck.DEFAULT_IDLE_BAIT_TICKS);
        assertTrue(f.bait().active());
    }

    @Test
    @DisplayName("a large snap after a freeze places a bait")
    void snapBaits() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        f.ticks(FreecamPatternCheck.DEFAULT_MIN_FROZEN_TICKS);
        turn(f, 150.0f);
        assertTrue(f.bait().active());
    }
}
