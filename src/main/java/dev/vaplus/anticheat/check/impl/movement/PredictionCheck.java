package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.simulation.SimulationResult;

/**
 * Prediction: sustained position-domain deviation from the movement engine.
 *
 * <p>The other movement checks compare one packet's delta with the best candidate, so a hack that
 * adds a small constant amount every tick keeps a small per-packet offset forever. This check uses
 * {@link SimulationResult#cumulativeOffset()}: the engine chains its <em>own</em> predicted
 * positions, so the same hack accumulates linearly (0.005/tick becomes 0.15 blocks after 30 ticks).
 *
 * <p>Only packets the engine explained ({@code COMPLETE}) and chains of at least {@code min-ticks}
 * count. Subtract the accumulated uncertainty, and only score new peaks of the remaining drift.
 * A single unexplained step followed by ordinary movement is not repeated evidence.
 */
public final class PredictionCheck extends Check implements PositionCheck {

    public static final double DEFAULT_CUMULATIVE_THRESHOLD = 0.15;
    public static final int DEFAULT_MIN_TICKS = 5;
    /** Ignore float jitter while the residual hovers around an old peak. */
    private static final double MIN_NEW_DRIFT = 0.001;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("prediction", CheckCategory.MOVEMENT)
            .displayName("Prediction")
            .description("Accumulating position error: sustained movement the engine cannot explain")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(8.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT)
            .build();

    private double threshold = DEFAULT_CUMULATIVE_THRESHOLD;
    private int minTicks = DEFAULT_MIN_TICKS;
    private int lastTicks;
    private double peakDrift;

    public PredictionCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        double configured = options.getDouble("cumulative-threshold", DEFAULT_CUMULATIVE_THRESHOLD);
        threshold = Double.isFinite(configured) && configured > 0.0 ? configured : DEFAULT_CUMULATIVE_THRESHOLD;
        int ticks = options.getInt("min-ticks", DEFAULT_MIN_TICKS);
        minTicks = Math.max(2, Math.min(200, ticks));
        onReset();
    }

    @Override
    protected void onReset() {
        lastTicks = 0;
        peakDrift = 0.0;
        resetBuffer();
    }

    @Override
    public void onPosition(MovementUpdate update) {
        SimulationResult simulation = player.simulation();
        int ticks = simulation.cumulativeTicks();
        if (isExempt() || !simulation.complete() || ticks <= 0) {
            onReset();
            return;
        }
        if (lastTicks > 0 && ticks != lastTicks + simulation.ticksSimulated()) {
            onReset();
        }
        lastTicks = ticks;
        double offset = simulation.cumulativeOffset();
        double uncertainty = simulation.cumulativeUncertainty();
        double drift = Math.max(0.0, offset - uncertainty);
        boolean growing = drift > peakDrift + MIN_NEW_DRIFT;
        if (growing) {
            peakDrift = drift;
        }
        if (debugging()) {
            debug(details(offset, uncertainty, drift, ticks) + " growing=" + growing);
        }
        if (ticks >= minTicks && growing && drift > threshold) {
            if (raiseBuffer(1.0)) {
                violation(details(offset, uncertainty, drift, ticks));
                resetBuffer();
            }
        } else {
            lowerBuffer();
        }
    }

    private String details(double offset, double uncertainty, double drift, int ticks) {
        return "cumulative=" + VisibilityNumbers.number(offset)
                + " uncertainty=" + VisibilityNumbers.number(uncertainty)
                + " drift=" + VisibilityNumbers.number(drift)
                + " ticks=" + ticks + " limit=" + VisibilityNumbers.number(threshold)
                + " buffer=" + VisibilityNumbers.number(buffer());
    }

    /** Small local formatter (keeps the hot path free of MessageFormat). */
    private static final class VisibilityNumbers {
        private VisibilityNumbers() {
        }

        static String number(double value) {
            return String.format(java.util.Locale.ROOT, "%.3f", value);
        }
    }
}
