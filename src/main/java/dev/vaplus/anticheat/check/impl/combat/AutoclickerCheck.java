package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

/**
 * Autoclicker: constant high click rates.
 *
 * <p>An autoclicker produces intervals that are both <em>fast</em> and <em>almost identical</em>
 * (the scheduler wakes up with sub-millisecond jitter). Humans are noisy: even drag/butterfly
 * clicking that reaches 15-20 CPS has a visible spread. The check therefore needs both conditions
 * at once - mean CPS above {@code max-cps} and a standard deviation below
 * {@code min-stddev-millis} - over at least {@code min-samples} attacks.
 *
 * <p>Marked experimental: hardware macros and high-end butterfly clicking are indistinguishable
 * from a good autoclicker at the packet level. Keep the buffer high on competitive servers.
 *
 * <p>Optional {@code regular} analyses lower-CPS consistency over longer, non-overlapping windows
 * using the coefficient of variation. Tick-quantized intervals (multiples of 50ms) never feed this
 * heuristic: vanilla already schedules input on that grid. Disabled until log-only calibration.
 */
public final class AutoclickerCheck extends Check implements CombatCheck {

    public static final int SAMPLES = 20;
    public static final double DEFAULT_MAX_CPS = 16.0;
    public static final double DEFAULT_MIN_STDDEV_MILLIS = 2.0;
    public static final int DEFAULT_MIN_SAMPLES = 12;
    public static final int DEFAULT_REGULAR_SAMPLES = 40;
    public static final double DEFAULT_REGULAR_MIN_CPS = 8.0;
    public static final double DEFAULT_REGULAR_MAX_CV = 0.04;
    private static final long MIN_INTERVAL_NANOS = 10_000_000L;
    private static final long MAX_INTERVAL_NANOS = 500_000_000L;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("autoclicker", CheckCategory.COMBAT)
            .displayName("Autoclicker")
            .description("Clicks at an inhuman constant rate")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(8.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT)
            .build();

    private final long[] intervals = new long[DEFAULT_REGULAR_SAMPLES];
    private int intervalIndex;
    private int intervalFilled;
    private long lastAttackNanos;
    private boolean attackKnown;
    private int regularNewSamples;

    private double maxCps = DEFAULT_MAX_CPS;
    private double minStddevMillis = DEFAULT_MIN_STDDEV_MILLIS;
    private int minSamples = DEFAULT_MIN_SAMPLES;
    private boolean checkRegular;
    private int regularSamples = DEFAULT_REGULAR_SAMPLES;
    private double regularMinCps = DEFAULT_REGULAR_MIN_CPS;
    private double regularMaxCv = DEFAULT_REGULAR_MAX_CV;

    public AutoclickerCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        maxCps = CombatOptions.positive(options, "max-cps", DEFAULT_MAX_CPS);
        minStddevMillis = CombatOptions.tolerance(options, "min-stddev-millis", DEFAULT_MIN_STDDEV_MILLIS);
        minSamples = Math.min(SAMPLES, CombatOptions.atLeast(options, "min-samples", DEFAULT_MIN_SAMPLES, 2));
        checkRegular = options.getBoolean("check-regular", false);
        regularSamples = Math.min(intervals.length,
                CombatOptions.atLeast(options, "regular-min-samples", DEFAULT_REGULAR_SAMPLES, 30));
        regularMinCps = CombatOptions.positive(options, "regular-min-cps", DEFAULT_REGULAR_MIN_CPS);
        regularMaxCv = Math.min(0.1,
                CombatOptions.positive(options, "regular-max-cv", DEFAULT_REGULAR_MAX_CV));
        onReset();
    }

    @Override
    protected void onReset() {
        intervalFilled = 0;
        intervalIndex = 0;
        lastAttackNanos = 0L;
        attackKnown = false;
        regularNewSamples = 0;
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (!attack.attacked()) {
            return;
        }
        if (isExempt()) {
            onReset();
            lowerBuffer();
            return;
        }
        long now = attack.timestampNanos();
        long previous = lastAttackNanos;
        lastAttackNanos = now;
        if (!attackKnown) {
            attackKnown = true;
            return;
        }
        long interval = now - previous;
        if (now <= previous || interval < MIN_INTERVAL_NANOS || interval > MAX_INTERVAL_NANOS) {
            // A burst, pause or clock discontinuity breaks the session. Do not filter individual
            // delays and then splice unrelated good-looking samples into a constant-rate window.
            onReset();
            lastAttackNanos = now;
            attackKnown = true;
            lowerBuffer();
            return;
        }
        intervals[intervalIndex] = interval;
        intervalIndex = (intervalIndex + 1) % intervals.length;
        if (intervalFilled < intervals.length) {
            intervalFilled++;
        }
        regularNewSamples++;
        if (intervalFilled < minSamples) {
            return;
        }
        int samples = Math.min(SAMPLES, intervalFilled);
        double mean = 0.0;
        for (int i = 0; i < samples; i++) {
            mean += recent(i);
        }
        mean /= samples;
        if (mean <= 0.0) {
            return;
        }
        double variance = 0.0;
        for (int i = 0; i < samples; i++) {
            double difference = recent(i) - mean;
            variance += difference * difference;
        }
        double stddevMillis = Math.sqrt(variance / samples) / 1_000_000.0;
        double cps = 1_000_000_000.0 / mean;
        if (debugging()) {
            debug("cps=" + CombatOptions.number(cps) + " stddev=" + CombatOptions.number(stddevMillis)
                    + "ms samples=" + samples + " buffer=" + CombatOptions.number(buffer()));
        }
        if (cps > maxCps && stddevMillis < minStddevMillis) {
            if (raiseBuffer(1.0)) {
                violation("cps=" + CombatOptions.number(cps)
                        + " stddev=" + CombatOptions.number(stddevMillis) + "ms"
                        + " samples=" + samples
                        + " buffer=" + CombatOptions.number(buffer()));
                resetBuffer();
                onReset();
            }
        } else {
            // Do not repay regular-pattern evidence on every low-CPS click. Repay it once per
            // independent regular verdict instead; otherwise it can never exceed the buffer.
            if (!checkRegular || cps > maxCps) {
                lowerBuffer();
            }
            regular();
        }
    }

    private long recent(int age) {
        return intervals[(intervalIndex - 1 - age + intervals.length) % intervals.length];
    }

    private void regular() {
        if (!checkRegular || intervalFilled < regularSamples || regularNewSamples < regularSamples) {
            return;
        }
        regularNewSamples = 0;
        double mean = 0.0;
        int tickQuantized = 0;
        for (int i = 0; i < regularSamples; i++) {
            long delay = recent(i);
            mean += delay;
            long remainder = delay % 50_000_000L;
            if (Math.min(remainder, 50_000_000L - remainder) <= 5_000_000L) {
                tickQuantized++;
            }
        }
        mean /= regularSamples;
        double variance = 0.0;
        for (int i = 0; i < regularSamples; i++) {
            double difference = recent(i) - mean;
            variance += difference * difference;
        }
        double cv = Math.sqrt(variance / regularSamples) / mean;
        double cps = 1_000_000_000.0 / mean;
        boolean regular = cps >= regularMinCps && cps <= maxCps && cv <= regularMaxCv
                && tickQuantized < regularSamples * 0.85;
        if (debugging()) {
            debug("regular cps=" + CombatOptions.number(cps) + " cv=" + CombatOptions.number(cv)
                    + " tick-grid=" + tickQuantized + "/" + regularSamples);
        }
        if (regular) {
            if (raiseBuffer(1.0)) {
                violation("regular cps=" + CombatOptions.number(cps) + " cv=" + CombatOptions.number(cv)
                        + " samples=" + regularSamples + " tick-grid=" + tickQuantized);
                resetBuffer();
                onReset();
            }
        } else {
            lowerBuffer();
        }
    }
}
