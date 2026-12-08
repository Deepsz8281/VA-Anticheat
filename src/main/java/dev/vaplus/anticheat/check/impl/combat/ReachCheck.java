package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.protocol.player.GameMode;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.impl.world.FreecamCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.player.state.PoseState;

import java.util.Arrays;

/**
 * Reach: attacking an entity from farther away than the attacker's interaction range allows.
 *
 * <h2>Lag-compensated judgement (1.21.2+ clients)</h2>
 * The client attacks the target where <em>it</em> saw it: some ticks in the past (round trip) and
 * interpolated between positions. Every attacked target therefore gets a per-tick position history,
 * and an attack is measured against every target box inside the lag window (round trip, last round
 * trip or oldest unacknowledged marker, plus {@code interpolation-ticks}), each segment between two
 * recorded positions as the union box of both. The attacker's eye is the box swept between its last
 * two tick positions (the attack is sent before the tick's movement), vertically every eye height
 * from crawling to standing, scaled by the {@code scale} attribute. The <em>smallest</em> distance
 * between the two boxes is compared with the {@code entity_interaction_range} attribute (vanilla 3.0;
 * at least 6 in creative) plus {@code compensated-tolerance}. Every uncertainty favours the player,
 * so the tolerance can be small: a 3.2-reach client is caught where the old fixed 3.2 limit was blind.
 *
 * <h2>Fallback</h2>
 * Without complete history (first hit on a target, the target appeared inside the window) or on
 * older clients without tick-end packets, the single current position is judged against the fixed
 * {@code max-reach} plus {@code hitbox-tolerance} (the previous behaviour). A lag window above
 * {@value #MAX_LAG_TICKS} ticks (typically marker answers held back to switch Reach off) is judged
 * against the target's whole recorded history (30 ticks) plus {@value #HELD_LAG_TOLERANCE}. Pending
 * attributes, a scaled attacker, a scaled target (non-default scale attribute) or unknown positions are not
 * judged at all.
 *
 * <p>Targets come from {@link NearbyPlayers}, which only tracks entities the server sent to this
 * viewer. Spectators are exempt through {@link CheckCategory#COMBAT}; creative players are not.
 */
public final class ReachCheck extends Check implements CombatCheck, ClientTickCheck {

    public static final double DEFAULT_MAX_REACH = 3.1;
    public static final double DEFAULT_TOLERANCE = 0.1;
    /** TUNING: blocks above the interaction range for compensated attacks. */
    public static final double DEFAULT_COMPENSATED_TOLERANCE = 0.03;
    /** Remote entities interpolate over 3 ticks; plus one tick of tick-phase jitter. */
    public static final int DEFAULT_INTERPOLATION_TICKS = 4;
    static final int MAX_LAG_TICKS = 16;
    /** TUNING: extra blocks when the lag window exceeds the limit and the whole history is used. */
    static final double HELD_LAG_TOLERANCE = 0.5;
    static final double CREATIVE_RANGE = 6.0;
    static final double CRAWL_EYE_HEIGHT = 0.4;
    static final double SCALE_EPSILON = 1.0e-6;

    private static final int RING = 32;
    private static final int MASK = RING - 1;
    private static final int TARGET_SLOTS = 4;
    private static final int FORGET_AFTER_TICKS = 200;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("reach", CheckCategory.COMBAT)
            .displayName("Reach")
            .description("Attacks an entity from beyond the interaction range (lag compensated)")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(4.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT)
            .build();

    private final ComponentKey<NearbyPlayers> trackedKey;

    private double maxReach = DEFAULT_MAX_REACH;
    private double tolerance = DEFAULT_TOLERANCE;
    private double compensatedTolerance = DEFAULT_COMPENSATED_TOLERANCE;
    private int interpolationTicks = DEFAULT_INTERPOLATION_TICKS;
    private boolean compensate = true;

    private long tick;
    private boolean attackThisTick;
    private int attackEntity;

    // attacker feet by tick
    private final double[] feetX = new double[RING];
    private final double[] feetY = new double[RING];
    private final double[] feetZ = new double[RING];
    private final boolean[] feetValid = new boolean[RING];

    // target histories: slot * RING + (tick & MASK); X NaN = unknown that tick
    private final int[] targetId = new int[TARGET_SLOTS];
    private final long[] targetSince = new long[TARGET_SLOTS];
    private final long[] targetUsed = new long[TARGET_SLOTS];
    private final double[] targetX = new double[TARGET_SLOTS * RING];
    private final double[] targetY = new double[TARGET_SLOTS * RING];
    private final double[] targetZ = new double[TARGET_SLOTS * RING];
    private final double[] targetHalf = new double[TARGET_SLOTS * RING];
    private final double[] targetHeight = new double[TARGET_SLOTS * RING];

    private double lastDistance = Double.NaN;
    private boolean lastCompensated;

    /** Test hook: replaces the measured round trip (milliseconds) when not negative. */
    long rttOverrideMillis = -1L;

    public ReachCheck(PlayerData player, ComponentKey<NearbyPlayers> trackedKey) {
        super(player, DESCRIPTOR);
        this.trackedKey = trackedKey;
        Arrays.fill(targetId, -1);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        maxReach = CombatOptions.positive(options, "max-reach", DEFAULT_MAX_REACH);
        tolerance = CombatOptions.tolerance(options, "hitbox-tolerance", DEFAULT_TOLERANCE);
        compensate = options.getBoolean("compensate", true);
        compensatedTolerance = Math.min(1.0,
                CombatOptions.tolerance(options, "compensated-tolerance", DEFAULT_COMPENSATED_TOLERANCE));
        interpolationTicks = Math.min(10,
                CombatOptions.atLeast(options, "interpolation-ticks", DEFAULT_INTERPOLATION_TICKS, 0));
    }

    @Override
    protected void onReset() {
        Arrays.fill(targetId, -1);
        Arrays.fill(feetValid, false);
        attackThisTick = false;
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (!attack.attacked()) {
            return;
        }
        if (isExempt()) {
            lowerBuffer();
            return;
        }
        NearbyPlayers tracked = player.component(trackedKey);
        int target = tracked.indexOf(attack.entityId());
        if (target >= 0 && tracked.scaled(target)) {
            // a scaled target's box is larger or smaller than the vanilla one: not judged
            return;
        }
        if (!compensate || !player.tickEndMode()) {
            judgeCurrent(attack.entityId());
            return;
        }
        if (!attackThisTick) {
            attackThisTick = true;
            attackEntity = attack.entityId();
        }
    }

    @Override
    public void onClientTick() {
        long current = ++tick;
        recordAttacker(current);
        recordTargets(current);
        if (!attackThisTick) {
            return;
        }
        attackThisTick = false;
        int slot = slotFor(attackEntity, current);
        if (slot < 0) {
            lowerBuffer();
            return;
        }
        judgeCompensated(slot, current);
    }

    // ---- history ------------------------------------------------------------------------------

    private void recordAttacker(long current) {
        int at = (int) (current & MASK);
        MovementState movement = player.movement();
        feetValid[at] = movement.positionKnown();
        feetX[at] = movement.x();
        feetY[at] = movement.y();
        feetZ[at] = movement.z();
    }

    private void recordTargets(long current) {
        NearbyPlayers tracked = null;
        for (int s = 0; s < TARGET_SLOTS; s++) {
            if (targetId[s] < 0) {
                continue;
            }
            if (current - targetUsed[s] > FORGET_AFTER_TICKS) {
                targetId[s] = -1;
                continue;
            }
            if (tracked == null) {
                tracked = player.component(trackedKey);
            }
            writeTarget(s, current, tracked);
        }
    }

    private void writeTarget(int s, long current, NearbyPlayers tracked) {
        int at = s * RING + (int) (current & MASK);
        int index = tracked.indexOf(targetId[s]);
        if (index < 0) {
            targetX[at] = Double.NaN;
            targetSince[s] = current + 1;
            return;
        }
        targetX[at] = tracked.x(index);
        targetY[at] = tracked.y(index);
        targetZ[at] = tracked.z(index);
        targetHalf[at] = tracked.halfWidth(index);
        targetHeight[at] = tracked.height(index);
    }

    private int slotFor(int entityId, long current) {
        int free = -1;
        int stalest = 0;
        for (int s = 0; s < TARGET_SLOTS; s++) {
            if (targetId[s] == entityId) {
                targetUsed[s] = current;
                return s;
            }
            if (targetId[s] < 0) {
                free = s;
            } else if (targetId[stalest] < 0 || targetUsed[s] < targetUsed[stalest]) {
                stalest = s;
            }
        }
        NearbyPlayers tracked = player.component(trackedKey);
        if (tracked.indexOf(entityId) < 0) {
            return -1;
        }
        int s = free >= 0 ? free : stalest;
        targetId[s] = entityId;
        targetSince[s] = current;
        targetUsed[s] = current;
        writeTarget(s, current, tracked);
        return s;
    }

    // ---- judgement ----------------------------------------------------------------------------

    private void judgeCompensated(int slot, long at) {
        int lag = lagTicks();
        // Over the lag limit (often marker answers held back on purpose, which used to switch Reach
        // off): judge against the whole recorded history with an extra tolerance instead.
        boolean overLag = lag > MAX_LAG_TICKS;
        if (overLag) {
            lag = RING - 2;
        }
        long oldest = at - lag;
        if (overLag && (targetSince[slot] > oldest || oldest <= 0)) {
            return;
        }
        if (targetSince[slot] > oldest || oldest <= 0 || at - oldest >= RING - 1) {
            // No complete history yet (first hit on this target): the previous single-position test.
            judgeCurrent(targetId[slot]);
            return;
        }
        AttributeState attributes = player.attributes();
        if (attributes.pending() || Math.abs(attributes.scale() - 1.0) > SCALE_EPSILON) {
            return;
        }
        int now = (int) (at & MASK);
        int before = (int) ((at - 1) & MASK);
        if (!feetValid[now] || !feetValid[before]) {
            return;
        }
        PoseState pose = player.pose();
        if (pose.gliding() || pose.swimming() || player.vehicle().inVehicle()) {
            return;
        }
        // Attacker eye: swept between the last two tick positions, every eye height from crawl to stand.
        double eyeMinX = Math.min(feetX[now], feetX[before]);
        double eyeMaxX = Math.max(feetX[now], feetX[before]);
        double eyeMinZ = Math.min(feetZ[now], feetZ[before]);
        double eyeMaxZ = Math.max(feetZ[now], feetZ[before]);
        double eyeMinY = Math.min(feetY[now], feetY[before]) + CRAWL_EYE_HEIGHT;
        double eyeMaxY = Math.max(feetY[now], feetY[before]) + FreecamCheck.STANDING_EYE_HEIGHT;

        double best = Double.MAX_VALUE;
        int base = slot * RING;
        for (long t = oldest; t <= at; t++) {
            int i = base + (int) (t & MASK);
            if (Double.isNaN(targetX[i])) {
                return;
            }
            int j = t > oldest ? base + (int) ((t - 1) & MASK) : i;
            double half = Math.max(targetHalf[i], targetHalf[j]);
            double minX = Math.min(targetX[i], targetX[j]) - half;
            double maxX = Math.max(targetX[i], targetX[j]) + half;
            double minY = Math.min(targetY[i], targetY[j]);
            double maxY = Math.max(targetY[i] + targetHeight[i], targetY[j] + targetHeight[j]);
            double minZ = Math.min(targetZ[i], targetZ[j]) - half;
            double maxZ = Math.max(targetZ[i], targetZ[j]) + half;
            double dx = gap(eyeMinX, eyeMaxX, minX, maxX);
            double dy = gap(eyeMinY, eyeMaxY, minY, maxY);
            double dz = gap(eyeMinZ, eyeMaxZ, minZ, maxZ);
            best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
        }
        double limit = interactionRange() + compensatedTolerance + (overLag ? HELD_LAG_TOLERANCE : 0.0);
        lastDistance = best;
        lastCompensated = true;
        if (debugging()) {
            debug("entity=" + targetId[slot] + " distance=" + CombatOptions.number(best)
                    + " limit=" + CombatOptions.number(limit) + " lag=" + lag + " buffer="
                    + CombatOptions.number(buffer()));
        }
        verdict(best, limit, "entity=" + targetId[slot] + " lag=" + (overLag ? "held" : String.valueOf(lag)));
    }

    /** Previous behaviour: the target's current position against the fixed limit. */
    private void judgeCurrent(int entityId) {
        NearbyPlayers tracked = player.component(trackedKey);
        int index = tracked.indexOf(entityId);
        MovementState movement = player.movement();
        if (index < 0 || !movement.positionKnown()) {
            lowerBuffer();
            return;
        }
        PoseState pose = player.pose();
        double eyeY = movement.y() + (pose.sneaking()
                ? FreecamCheck.SNEAKING_EYE_HEIGHT : FreecamCheck.STANDING_EYE_HEIGHT) * player.attributes().scale();
        double distance = distanceToHitbox(movement.x(), eyeY, movement.z(), tracked, index, tolerance);
        double limit = Math.max(maxReach, interactionRange() + (maxReach - 3.0));
        lastDistance = distance;
        lastCompensated = false;
        if (debugging()) {
            debug("entity=" + entityId + " distance=" + CombatOptions.number(distance)
                    + " limit=" + CombatOptions.number(limit) + " (uncompensated) buffer="
                    + CombatOptions.number(buffer()));
        }
        verdict(distance, limit, "entity=" + entityId + " uncompensated");
    }

    private void verdict(double distance, double limit, String context) {
        if (distance > limit) {
            if (raiseBuffer(1.0)) {
                violation(context
                        + " distance=" + CombatOptions.number(distance)
                        + " limit=" + CombatOptions.number(limit)
                        + " buffer=" + CombatOptions.number(buffer()));
                resetBuffer();
            }
        } else {
            lowerBuffer();
        }
    }

    /** The attacker's entity interaction range: the attribute, at least 6 in creative. */
    double interactionRange() {
        double range = player.attributes().value(AttributeState.ENTITY_INTERACTION_RANGE);
        if (!(range > 0.0)) {
            range = AttributeState.DEFAULT_ENTITY_INTERACTION_RANGE;
        }
        if (player.abilities().gameMode() == GameMode.CREATIVE) {
            range = Math.max(range, CREATIVE_RANGE);
        }
        return range;
    }

    private int lagTicks() {
        long rtt = rttOverrideMillis;
        if (rtt < 0) {
            rtt = Math.max(player.acks().smoothedRttMillis(), player.acks().rttMillis());
            rtt = Math.max(rtt, player.acks().oldestPendingAgeNanos() / 1_000_000L);
        }
        if (rtt > 10_000L) {
            return MAX_LAG_TICKS + 1;
        }
        int network = rtt <= 0 ? 0 : (int) ((rtt + 49) / 50);
        return network + interpolationTicks;
    }

    /** Gap between two intervals on one axis (0 when they overlap). */
    private static double gap(double aMin, double aMax, double bMin, double bMax) {
        if (aMax < bMin) {
            return bMin - aMax;
        }
        return bMax < aMin ? aMin - bMax : 0.0;
    }

    /** Distance from the eye to the closest point of the target's box, expanded by {@code expand}. */
    static double distanceToHitbox(double eyeX, double eyeY, double eyeZ, NearbyPlayers tracked, int index,
                                   double expand) {
        double half = tracked.halfWidth(index) + expand;
        double height = tracked.height(index);
        double minX = tracked.x(index) - half;
        double maxX = tracked.x(index) + half;
        double minY = tracked.y(index) - expand;
        double maxY = tracked.y(index) + height + expand;
        double minZ = tracked.z(index) - half;
        double maxZ = tracked.z(index) + half;
        double dx = axisDistance(eyeX, minX, maxX);
        double dy = axisDistance(eyeY, minY, maxY);
        double dz = axisDistance(eyeZ, minZ, maxZ);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double axisDistance(double value, double min, double max) {
        if (value < min) {
            return min - value;
        }
        return value > max ? value - max : 0.0;
    }

    /** Last measured distance (tests, diagnostics). */
    double lastDistance() {
        return lastDistance;
    }

    /** Whether the last judged attack used the lag-compensated path (tests, diagnostics). */
    boolean lastCompensated() {
        return lastCompensated;
    }
}
