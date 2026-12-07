package dev.vaplus.anticheat.check.impl.packet;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.impl.combat.EntityAttack;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.Arrays;

/**
 * Backtrack / combat FakeLag: the ping-marker round trip rises only while the player fights.
 * Backtrack modules hold back the server's entity movement packets while a target is in reach, so
 * the client still sees (and hits) the target where it was; the markers queued behind those packets
 * are answered late. Lag that is not chosen by the client hits fights and peaceful play alike.
 *
 * <p>Every acknowledged marker is a sample, filed as "combat" when the player attacked within
 * {@code combat-ticks} client ticks, otherwise as "idle". With at least {@code min-samples} in each
 * window, a combat median above {@code idle median x ratio + offset-millis} is flagged. Samples older
 * than {@code max-sample-age-seconds} do not count: a player who fights without pause would
 * otherwise be judged against idle round trips from long ago, before the connection got worse.
 * Experimental:
 * a real connection that degrades exactly during a fight can look the same, run with log-only first.
 */
public final class BacktrackCheck extends Check implements CombatCheck, ClientTickCheck {

    public static final int DEFAULT_COMBAT_TICKS = 40;
    public static final int DEFAULT_WINDOW = 40;
    public static final int DEFAULT_MIN_SAMPLES = 15;
    public static final double DEFAULT_RATIO = 2.0;
    public static final long DEFAULT_OFFSET_MILLIS = 100L;
    public static final int DEFAULT_MAX_SAMPLE_AGE_SECONDS = 60;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("backtrack", CheckCategory.COMBAT)
            .displayName("Backtrack")
            .description("Round trip rises only while fighting (backtrack, combat fake lag)")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT)
            .build();

    private int combatTicks = DEFAULT_COMBAT_TICKS;
    private int minSamples = DEFAULT_MIN_SAMPLES;
    private double ratio = DEFAULT_RATIO;
    private long offsetMillis = DEFAULT_OFFSET_MILLIS;
    private long maxSampleAgeNanos = DEFAULT_MAX_SAMPLE_AGE_SECONDS * NANOS_PER_SECOND;

    private long[] combat = new long[DEFAULT_WINDOW];
    private long[] combatAt = new long[DEFAULT_WINDOW];
    private long[] idle = new long[DEFAULT_WINDOW];
    private long[] idleAt = new long[DEFAULT_WINDOW];
    /** Reused for the medians: judging runs on the network thread for every combat sample. */
    private long[] scratch = new long[DEFAULT_WINDOW];
    private int combatCount;
    private int combatHead;
    private int idleCount;
    private int idleHead;
    private long lastAttackTick = Long.MIN_VALUE / 2;
    private long seenMarker = -1L;

    public BacktrackCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int ticks = options.getInt("combat-ticks", DEFAULT_COMBAT_TICKS);
        combatTicks = ticks >= 5 && ticks <= 400 ? ticks : DEFAULT_COMBAT_TICKS;
        int w = options.getInt("window", DEFAULT_WINDOW);
        int window = w >= 10 && w <= 400 ? w : DEFAULT_WINDOW;
        int samples = options.getInt("min-samples", DEFAULT_MIN_SAMPLES);
        minSamples = Math.min(window, samples >= 5 && samples <= 400 ? samples : DEFAULT_MIN_SAMPLES);
        double r = options.getDouble("ratio", DEFAULT_RATIO);
        ratio = Double.isFinite(r) && r >= 1.0 && r <= 20.0 ? r : DEFAULT_RATIO;
        int offset = options.getInt("offset-millis", (int) DEFAULT_OFFSET_MILLIS);
        offsetMillis = offset >= 0 && offset <= 10_000 ? offset : DEFAULT_OFFSET_MILLIS;
        int age = options.getInt("max-sample-age-seconds", DEFAULT_MAX_SAMPLE_AGE_SECONDS);
        maxSampleAgeNanos = (age >= 10 && age <= 3600 ? age : DEFAULT_MAX_SAMPLE_AGE_SECONDS) * NANOS_PER_SECOND;
        combat = new long[window];
        combatAt = new long[window];
        idle = new long[window];
        idleAt = new long[window];
        scratch = new long[window];
        combatCount = combatHead = idleCount = idleHead = 0;
    }

    @Override
    protected void onReset() {
        combatCount = combatHead = 0;
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (attack.attacked()) {
            lastAttackTick = player.clientTicks();
        }
    }

    @Override
    public void onClientTick() {
        long marker = player.acks().lastAckedMarker();
        if (marker == seenMarker) {
            return;
        }
        seenMarker = marker;
        long rtt = player.acks().rttMillis();
        if (rtt >= 0) {
            onSample(rtt, player.clientTicks() - lastAttackTick <= combatTicks, player.context().time().nanoTime());
        }
    }

    /** Primitive entry point (tests): one marker round trip, taken in or out of combat, now. */
    void onSample(long rttMillis, boolean inCombat) {
        onSample(rttMillis, inCombat, player.context().time().nanoTime());
    }

    /** Primitive entry point (tests): one marker round trip, taken in or out of combat at {@code nowNanos}. */
    void onSample(long rttMillis, boolean inCombat, long nowNanos) {
        if (inCombat) {
            combat[combatHead] = rttMillis;
            combatAt[combatHead] = nowNanos;
            combatHead = (combatHead + 1) % combat.length;
            combatCount = Math.min(combat.length, combatCount + 1);
        } else {
            idle[idleHead] = rttMillis;
            idleAt[idleHead] = nowNanos;
            idleHead = (idleHead + 1) % idle.length;
            idleCount = Math.min(idle.length, idleCount + 1);
            return;
        }
        if (combatCount < minSamples || idleCount < minSamples || isExempt()) {
            return;
        }
        long combatMedian = freshMedian(combat, combatAt, combatCount, nowNanos);
        long idleMedian = freshMedian(idle, idleAt, idleCount, nowNanos);
        if (combatMedian < 0 || idleMedian < 0) {
            return;
        }
        long allowed = Math.round(idleMedian * ratio) + offsetMillis;
        if (combatMedian <= allowed) {
            lowerBuffer(0.02);
            return;
        }
        String details = "combat round trip median " + combatMedian + " ms vs " + idleMedian
                + " ms outside combat (max " + allowed + " ms)";
        combatCount = 0;
        combatHead = 0;
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }

    /**
     * Median of the samples taken within {@code max-sample-age-seconds} of {@code nowNanos}, or -1
     * with fewer than {@code min-samples} of them. Uses the scratch buffer: no allocation (the
     * window is at most 400, small enough that the primitive sort sorts in place).
     */
    private long freshMedian(long[] values, long[] takenAt, int count, long nowNanos) {
        int fresh = 0;
        for (int i = 0; i < count; i++) {
            if (nowNanos - takenAt[i] <= maxSampleAgeNanos) {
                scratch[fresh++] = values[i];
            }
        }
        if (fresh < minSamples) {
            return -1L;
        }
        Arrays.sort(scratch, 0, fresh);
        return scratch[fresh / 2];
    }
}
