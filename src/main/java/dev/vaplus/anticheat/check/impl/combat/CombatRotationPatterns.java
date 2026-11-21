package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.movement.LookChange;

/**
 * Optional, uncalibrated combat heuristics, not proofs of illegal mouse input. Kept inside Aim's
 * existing violation pipeline. Primitive state is owner-thread confined and bounded per player.
 */
final class CombatRotationPatterns {

    enum Signal { NONE, CONSTANT, SNAP_STOP }

    static final int DEFAULT_CONSTANT_TICKS = 30;
    static final int DEFAULT_STOP_WINDOW = 8;
    static final int DEFAULT_STOP_MIN = 6;
    private static final double CONSTANT_EPSILON = 0.002;
    private static final double MIN_CONSTANT_YAW = 1.0;
    private static final double MAX_CONSTANT_YAW = 15.0;
    private static final double STOP_JUMP = 35.0;
    private static final double STOP_DELTA = 0.1;
    private static final int MIN_CONSTANT_ATTACKS = 3;

    private boolean constantEnabled;
    private boolean stopEnabled;
    private int constantTicks = DEFAULT_CONSTANT_TICKS;
    private int stopWindow = DEFAULT_STOP_WINDOW;
    private int stopMin = DEFAULT_STOP_MIN;
    private long rotationTick = Long.MIN_VALUE;
    private double baseYaw;
    private double basePitch;
    private int streak;
    private int streakAttacks;
    private long countedAttackTick = Long.MIN_VALUE;
    private boolean stopPending;
    private boolean stopAttacked;
    private long stopTick;
    private int stopEpisodes;
    private int stoppedEpisodes;
    private long lastEpisodeTick = Long.MIN_VALUE;

    void configure(boolean constant, boolean stop, int ticks, int window, int minimum) {
        constantEnabled = constant;
        stopEnabled = stop;
        constantTicks = ticks;
        stopWindow = window;
        stopMin = minimum;
        reset();
    }

    void reset() {
        rotationTick = Long.MIN_VALUE;
        clearConstant();
        stopPending = false;
        stopEpisodes = 0;
        stoppedEpisodes = 0;
        lastEpisodeTick = Long.MIN_VALUE;
    }

    void onAttack(long tick) {
        if (streak > 0 && tick == rotationTick && tick != countedAttackTick) {
            countedAttackTick = tick;
            streakAttacks++;
        }
        if (stopPending && tick >= stopTick && tick - stopTick <= 1) {
            stopAttacked = true;
        }
    }

    Signal onRotation(LookChange change, long tick, boolean inCombat) {
        if (!constantEnabled && !stopEnabled) {
            return Signal.NONE;
        }
        double yaw = AimCheck.wrap((double) change.toYaw() - change.fromYaw());
        double pitch = (double) change.toPitch() - change.fromPitch();
        if (!Double.isFinite(yaw) || !Double.isFinite(pitch)
                || Math.abs(change.fromPitch()) >= 85.0 || Math.abs(change.toPitch()) >= 85.0
                || Math.abs(change.fromYaw()) >= AimCheck.MAX_JUDGED_YAW
                || Math.abs(change.toYaw()) >= AimCheck.MAX_JUDGED_YAW) {
            reset();
            return Signal.NONE;
        }
        // Extra rotation packets are not extra ticks or independent evidence.
        if (tick == rotationTick) {
            clearConstant();
            stopPending = false;
            return Signal.NONE;
        }
        long previousTick = rotationTick;
        rotationTick = tick;
        Signal stop = stopEnabled ? stop(yaw, pitch, tick) : Signal.NONE;
        if (!constantEnabled || !inCombat || Math.abs(yaw) < MIN_CONSTANT_YAW
                || Math.abs(yaw) > MAX_CONSTANT_YAW || Math.abs(pitch) > MAX_CONSTANT_YAW) {
            clearConstant();
            return stop;
        }
        // Compare SIGNED deltas to the first delta, not to a drifting adjacent sample. Horizontal
        // mouse swipes are allowed; a static pitch alone never supplies evidence.
        if (previousTick != tick - 1 || streak == 0
                || Math.abs(yaw - baseYaw) > CONSTANT_EPSILON
                || Math.abs(pitch - basePitch) > CONSTANT_EPSILON) {
            clearConstant();
            baseYaw = yaw;
            basePitch = pitch;
        }
        streak++;
        if (streak >= constantTicks && streakAttacks >= MIN_CONSTANT_ATTACKS) {
            clearConstant();
            return stop == Signal.NONE ? Signal.CONSTANT : stop;
        }
        return stop;
    }

    private Signal stop(double yaw, double pitch, long tick) {
        Signal signal = Signal.NONE;
        if (lastEpisodeTick != Long.MIN_VALUE && tick - lastEpisodeTick > 100) {
            stopEpisodes = 0;
            stoppedEpisodes = 0;
        }
        if (stopPending) {
            // Must be the very next client tick, with an attack AFTER the departure rotation.
            if (tick == stopTick + 1 && stopAttacked) {
                stopEpisodes++;
                if (Math.hypot(yaw, pitch) <= STOP_DELTA) {
                    stoppedEpisodes++;
                }
                lastEpisodeTick = tick;
                if (stopEpisodes >= stopWindow) {
                    if (stoppedEpisodes >= stopMin) {
                        signal = Signal.SNAP_STOP;
                    }
                    // Non-overlapping batches: a single flick cannot be counted repeatedly.
                    stopEpisodes = 0;
                    stoppedEpisodes = 0;
                }
            }
            stopPending = false;
        }
        if (Math.hypot(yaw, pitch) >= STOP_JUMP) {
            stopPending = true;
            stopAttacked = false;
            stopTick = tick;
        }
        return signal;
    }

    private void clearConstant() {
        streak = 0;
        streakAttacks = 0;
        countedAttackTick = Long.MIN_VALUE;
    }
}
