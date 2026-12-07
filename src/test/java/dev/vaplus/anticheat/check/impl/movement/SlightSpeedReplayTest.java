package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.testutil.replay.scenarios.CheckReplay;
import dev.vaplus.anticheat.testutil.replay.scenarios.Frame;
import dev.vaplus.anticheat.testutil.replay.scenarios.MovementScenarios;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slight speed hacks: vanilla movement with every horizontal delta scaled by a small factor (the
 * "speed multiplier" / "+10%" modules that stay under fixed limits). Only the prediction offset can
 * see these; the physical bound of the limit signal is far away.
 */
@DisplayName("Slight speed hacks (+5% / +10%) through the full pipeline")
class SlightSpeedReplayTest {

    private static List<Frame> scaled(List<Frame> legit, double factor) {
        List<Frame> frames = new ArrayList<>(legit.size());
        for (Frame frame : legit) {
            frames.add(new Frame(frame.dx() * factor, frame.dy(), frame.dz() * factor, frame.onGround()));
        }
        return frames;
    }

    private static String describe(CheckReplay replay) {
        return "prediction vl=" + replay.check(PredictionCheck.class).violationCount()
                + " speed vl=" + replay.check(SpeedCheck.class).violationCount()
                + " buffer=" + replay.check(SpeedCheck.class).buffer()
                + " statuses=" + replay.statuses();
    }

    private static boolean caught(CheckReplay replay) {
        return replay.check(PredictionCheck.class).violationCount() + replay.check(SpeedCheck.class).violationCount() > 0;
    }

    @Test
    @DisplayName("+10% while sprinting on stone flags within 40 ticks")
    void tenPercentSprint() {
        List<Frame> frames = scaled(MovementScenarios.sprint(40), 1.10);
        CheckReplay replay = MovementReplays.onStone().play(frames);
        MovementReplays.assertAllFramesSimulated(replay, frames.size());
        assertTrue(caught(replay), describe(replay));
    }

    @Test
    @DisplayName("+10% while sprint-jumping flags within 40 ticks")
    void tenPercentSprintJump() {
        List<Frame> frames = scaled(MovementScenarios.sprintJumping(40), 1.10);
        CheckReplay replay = MovementReplays.onStone().play(frames);
        MovementReplays.assertAllFramesSimulated(replay, frames.size());
        assertTrue(caught(replay), describe(replay));
    }

    @Test
    @DisplayName("+5% while walking flags within 60 ticks")
    void fivePercentWalk() {
        List<Frame> frames = scaled(MovementScenarios.walk(60), 1.05);
        CheckReplay replay = MovementReplays.onStone().play(frames);
        MovementReplays.assertAllFramesSimulated(replay, frames.size());
        assertTrue(caught(replay), describe(replay));
    }

    @Test
    @DisplayName("unscaled vanilla walking, sprinting and sprint-jumping never raise prediction")
    void legitNeverFlags() {
        for (List<Frame> frames : List.of(MovementScenarios.walk(60), MovementScenarios.sprint(60),
                MovementScenarios.sprintJumping(60))) {
            CheckReplay replay = MovementReplays.onStone().play(frames);
            org.junit.jupiter.api.Assertions.assertEquals(0,
                    replay.check(PredictionCheck.class).violationCount(), describe(replay));
            org.junit.jupiter.api.Assertions.assertEquals(0.0, replay.check(PredictionCheck.class).buffer());
        }
    }

    @Test
    @DisplayName("+2% is still caught within 80 ticks (walking and sprint-jumping)")
    void twoPercent() {
        assertTrue(caught(MovementReplays.onStone().play(scaled(MovementScenarios.walk(80), 1.02))));
        assertTrue(caught(MovementReplays.onStone().play(scaled(MovementScenarios.sprintJumping(80), 1.02))));
    }
}
