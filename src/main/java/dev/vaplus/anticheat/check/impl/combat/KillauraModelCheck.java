package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.RotationCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.movement.LookChange;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;

/** Opt-in shadow check for the learned model; independent of the rule-based KillAura check. */
public final class KillauraModelCheck extends Check implements CombatCheck, RotationCheck, ClientTickCheck {

    // Windowing and feature gates shared with scripts/train_killaura.py.
    private static final int WINDOW = 8;
    private static final int REQUIRED_WINDOWS = 2;
    private static final double MIN_YAW_MISS = 0.10;
    private static final long MIN_GAP_NANOS = 10_000_000L;
    private static final long MAX_GAP_NANOS = 2_000_000_000L;
    private static final long NEXT_LOOK_NANOS = 75_000_000L;
    private static final double SQRT_TWO = Math.sqrt(2.0);

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("killaura-model", CheckCategory.COMBAT)
            .displayName("KillAura Model")
            .description("Experimental similarity to recorded KillAura patterns")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.COMBAT).withEnabled(false).withProfile("alerts-only"))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.VEHICLE)
            .build();

    private final ComponentKey<NearbyPlayers> trackedKey;
    private final KillauraModel model;

    private boolean attackKnown;
    private int target;
    private long attackNanos;
    private boolean pending;
    private double targetYaw;
    private double yawAllowance;
    private double pendingMiss;
    private double pendingGapMillis;

    private int count;
    private double missSum;
    private double gapSum;
    private double gapSquaredSum;
    private int matchingWindows;

    public KillauraModelCheck(PlayerData player, ComponentKey<NearbyPlayers> trackedKey) {
        this(player, trackedKey, KillauraModel.bundled());
    }

    KillauraModelCheck(PlayerData player, ComponentKey<NearbyPlayers> trackedKey, KillauraModel model) {
        super(player, DESCRIPTOR);
        this.trackedKey = trackedKey;
        this.model = model;
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        onReset();
    }

    @Override
    protected void onReset() {
        attackKnown = false;
        pending = false;
        matchingWindows = 0;
        clearWindow();
    }

    private void clearWindow() {
        count = 0;
        missSum = 0.0;
        gapSum = 0.0;
        gapSquaredSum = 0.0;
    }

    private boolean canScore() {
        // Never use this positive-only model for punishment, even if configured.
        return model != null && logOnly() && !isExempt() && !player.vehicle().inVehicle();
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (!attack.attacked()) {
            return;
        }
        if (!canScore()) {
            onReset();
            return;
        }
        finishAttack();

        NearbyPlayers tracked = player.component(trackedKey);
        MovementState movement = player.movement();
        int index = tracked.indexOf(attack.entityId());
        if (index < 0 || !tracked.isPlayer(index) || tracked.scaled(index)
                || !movement.positionKnown() || !movement.rotationKnown()) {
            onReset();
            return;
        }
        double dx = tracked.x(index) - movement.x();
        double dz = tracked.z(index) - movement.z();
        double distance = Math.hypot(dx, dz);
        if (!(distance <= 6.0)) {
            onReset();
            return;
        }

        long now = attack.timestampNanos();
        long gap = attackKnown ? now - attackNanos : 0L;
        if (target != attack.entityId() || gap < MIN_GAP_NANOS || gap > MAX_GAP_NANOS) {
            onReset();
        }
        attackKnown = true;
        target = attack.entityId();
        attackNanos = now;
        pending = true;
        pendingGapMillis = gap / 1_000_000.0;
        targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double radius = SQRT_TWO * tracked.halfWidth(index);
        yawAllowance = distance <= radius ? 180.0 : Math.toDegrees(Math.asin(radius / distance));
        pendingMiss = KillauraModel.yawMiss(movement.yaw(), targetYaw, yawAllowance);
    }

    @Override
    public void onRotation(LookChange change) {
        if (!attackKnown) {
            return;
        }
        if (change.teleport() || !canScore()) {
            onReset();
        } else if (pending) {
            long delay = change.timestampNanos() - attackNanos;
            if (delay >= 0 && delay <= NEXT_LOOK_NANOS) {
                // A legitimate click may be sent before the packet with the same frame's look.
                pendingMiss = Math.min(pendingMiss, KillauraModel.yawMiss(change.toYaw(), targetYaw, yawAllowance));
            }
            finishAttack();
        }
    }

    @Override
    public void onClientTick() {
        if (!attackKnown) {
            return;
        }
        if (!canScore()) {
            onReset();
            return;
        }
        long elapsed = player.context().time().nanoTime() - attackNanos;
        if (elapsed > NEXT_LOOK_NANOS) {
            finishAttack();
        }
        if (elapsed > MAX_GAP_NANOS) {
            onReset();
        }
    }

    private void finishAttack() {
        if (!pending) {
            return;
        }
        pending = false;
        if (count > 0) {
            gapSum += pendingGapMillis;
            gapSquaredSum += pendingGapMillis * pendingGapMillis;
        }
        missSum += pendingMiss;
        if (++count < WINDOW) {
            return;
        }

        double yawMiss = missSum / WINDOW;
        double meanGap = gapSum / (WINDOW - 1);
        double cadence = KillauraModel.cadenceStability(meanGap, gapSquaredSum / (WINDOW - 1));
        double similarity = model.similarity(yawMiss, KillauraModel.attackSpeed(meanGap), cadence);
        clearWindow();
        // The training set is too narrow to treat a fast or regular rhythm alone as evidence.
        matchingWindows = yawMiss >= MIN_YAW_MISS && similarity >= model.threshold() ? matchingWindows + 1 : 0;
        boolean report = matchingWindows == REQUIRED_WINDOWS;
        boolean debug = debugging();
        if (report || debug) {
            String details = "v" + KillauraModel.VERSION + " similarity=" + CombatOptions.number(similarity)
                    + " yaw-miss=" + CombatOptions.number(yawMiss)
                    + " interval=" + CombatOptions.number(meanGap) + "ms cadence=" + CombatOptions.number(cadence)
                    + " windows=" + matchingWindows + "/" + REQUIRED_WINDOWS;
            if (debug) {
                debug(details);
            }
            if (report) {
                matchingWindows = 0;
                violation(details);
            }
        }
    }
}
