package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.movement.LookChange;
import org.junit.jupiter.api.Test;

import static dev.vaplus.anticheat.check.impl.combat.CombatRotationPatterns.Signal.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CombatRotationPatternsTest {

    private final CombatRotationPatterns patterns = new CombatRotationPatterns();
    private float yaw;
    private float pitch;

    CombatRotationPatternsTest() {
        patterns.configure(true, true, 30, 8, 6);
    }

    private CombatRotationPatterns.Signal rotate(long tick, float dx, float dy, boolean combat) {
        LookChange change = new LookChange();
        change.assign(yaw, pitch, yaw + dx, pitch + dy, false, 0L);
        yaw += dx;
        pitch += dy;
        return patterns.onRotation(change, tick, combat);
    }

    @Test
    void sustainedSignedRotationsWithAttacksSupplyOneIndependentVerdict() {
        for (int tick = 0; tick < 30; tick++) {
            assertEquals(tick == 29 ? CONSTANT : NONE, rotate(tick, 2f, 0.1f, true));
            if (tick % 5 == 0) {
                patterns.onAttack(tick);
            }
        }
        assertEquals(NONE, rotate(30, 2f, 0.1f, true), "batch was consumed");
    }

    @Test
    void freeLookAndShortHorizontalSwipesAreNotEvidence() {
        for (int tick = 0; tick < 200; tick++) {
            assertEquals(NONE, rotate(tick, 2f, 0f, false));
        }
        patterns.reset();
        for (int tick = 200; tick < 215; tick++) {
            assertEquals(NONE, rotate(tick, 16f, 0f, true), "pitch lock alone is not judged");
            patterns.onAttack(tick);
        }
    }

    @Test
    void reversingDirectionAndDriftingDeltasBreakTheConstantStreak() {
        for (int tick = 0; tick < 200; tick++) {
            assertEquals(NONE, rotate(tick, tick % 2 == 0 ? 2f : -2f, 0f, true));
            patterns.onAttack(tick);
        }
        patterns.reset();
        for (int tick = 200; tick < 400; tick++) {
            assertEquals(NONE, rotate(tick, 2f + (tick % 25) * 0.001f, 0f, true));
            patterns.onAttack(tick);
        }
    }

    @Test
    void extraPacketsAndMissingTicksCannotManufactureConstantEvidence() {
        for (int tick = 0; tick < 100; tick++) {
            assertEquals(NONE, rotate(tick, 2f, 0f, true));
            patterns.onAttack(tick);
            assertEquals(NONE, rotate(tick, 2f, 0f, true));
        }
        patterns.reset();
        for (int tick = 100; tick < 300; tick += 2) {
            assertEquals(NONE, rotate(tick, 2f, 0f, true));
            patterns.onAttack(tick);
        }
    }

    @Test
    void onlyRepeatedAttackThenImmediateStopEpisodesSupplyEvidence() {
        for (int episode = 0; episode < 8; episode++) {
            long tick = episode * 3L;
            assertEquals(NONE, rotate(tick, 40f, 0f, true));
            patterns.onAttack(tick);
            assertEquals(episode == 7 ? SNAP_STOP : NONE, rotate(tick + 1, 0f, 0.05f, true));
        }
        assertEquals(NONE, rotate(24, 40f, 0f, true));
        patterns.onAttack(24);
        assertEquals(NONE, rotate(25, 0f, 0.05f, true), "episode batch was consumed");
    }

    @Test
    void attackBeforeJumpAndStoppedYawWithMovingPitchDoNotCount() {
        for (int episode = 0; episode < 20; episode++) {
            long tick = episode * 4L;
            patterns.onAttack(tick);
            assertEquals(NONE, rotate(tick, 40f, 0f, true));
            assertEquals(NONE, rotate(tick + 1, 0f, 0f, true));
        }
        patterns.reset();
        for (int episode = 20; episode < 40; episode++) {
            long tick = episode * 4L;
            assertEquals(NONE, rotate(tick, 40f, 0f, true));
            patterns.onAttack(tick);
            assertEquals(NONE, rotate(tick + 1, 0f, 1f, true));
        }
    }

    @Test
    void missingStopPacketAndIsolatedFlicksAreNotEvidence() {
        for (int episode = 0; episode < 10; episode++) {
            long tick = episode * 4L;
            assertEquals(NONE, rotate(tick, 40f, 0f, true));
            patterns.onAttack(tick);
            assertEquals(NONE, rotate(tick + 2, 0f, 0f, true));
        }
        patterns.reset();
        for (int episode = 0; episode < 10; episode++) {
            long tick = 100 + episode * 200L;
            assertEquals(NONE, rotate(tick, 40f, 0f, true));
            patterns.onAttack(tick);
            assertEquals(NONE, rotate(tick + 1, 0f, 0f, true));
        }
    }

    @Test
    void clampResetAndDisabledOptionsDiscardEvidence() {
        for (int tick = 0; tick < 29; tick++) {
            assertEquals(NONE, rotate(tick, 2f, 0f, true));
            patterns.onAttack(tick);
        }
        patterns.reset();
        assertEquals(NONE, rotate(29, 2f, 0f, true));
        pitch = 89f;
        for (int tick = 30; tick < 100; tick++) {
            assertEquals(NONE, rotate(tick, 2f, 0f, true));
            patterns.onAttack(tick);
        }
        pitch = 0f;
        patterns.configure(false, false, 30, 8, 6);
        for (int tick = 100; tick < 200; tick++) {
            assertEquals(NONE, rotate(tick, 2f, 0f, true));
            patterns.onAttack(tick);
        }
    }
}
