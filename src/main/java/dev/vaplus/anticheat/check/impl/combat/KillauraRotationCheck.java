package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.RotationCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.diagnostics.RotationTrace;
import dev.vaplus.anticheat.diagnostics.RotationTrace.CenterLook;
import dev.vaplus.anticheat.diagnostics.RotationTrace.Look;
import dev.vaplus.anticheat.diagnostics.RotationTrace.Status;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.movement.LookChange;
import dev.vaplus.anticheat.pipeline.TeleportQueue;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** Records attack-centred rotation windows. No scores, VL, alerts, or actions. */
public final class KillauraRotationCheck extends Check implements RotationCheck, CombatCheck, ClientTickCheck, OutboundPacketCheck {

    private static final int SIDE = RotationTrace.SIDE_TICKS;
    private static final int WINDOW = 2 * SIDE + 1;
    private static final long MIN_TICK_NANOS = 10_000_000L;
    private static final long MAX_TICK_NANOS = 150_000_000L;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("killaura-rotation", CheckCategory.COMBAT)
            .displayName("KillAura Rotation Capture")
            .description("Local research capture of look packets around a selected player's PvP attacks")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.COMBAT).withEnabled(false).withProfile("alerts-only"))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.VEHICLE)
            .build();

    private record Anchor(int target, double yawMiss, boolean lookBefore) {
    }

    private record Frame(long tick, boolean timed, int looks, boolean safeLook, float yaw, float pitch,
                         int attacks, int attackTarget, Anchor anchor) {
    }

    private final ComponentKey<NearbyPlayers> trackedKey;
    private final Consumer<RotationTrace> capture;
    private final TeleportQueue teleports;

    private Frame[] frames;
    private UUID session;
    private long lastClosedTick = -1;
    private long lastBoundaryNanos;
    private long lastEmittedTick = -1;

    private int looks;
    private boolean safeLook;
    private float yaw, pitch;
    private int attacks, attackTarget;
    private Anchor anchor;
    private boolean nextLookMayBeForced;

    KillauraRotationCheck(PlayerData player, ComponentKey<NearbyPlayers> trackedKey, Consumer<RotationTrace> capture) {
        super(player, DESCRIPTOR);
        this.trackedKey = trackedKey;
        this.capture = capture;
        this.teleports = TeleportQueue.resolve(player);
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        String selected = settings.options().getString("capture-player", "").trim();
        boolean recording = settings.enabled() && logOnly() && !selected.isEmpty() && selected.equalsIgnoreCase(player.name());
        frames = recording ? new Frame[WINDOW] : null;
        session = recording ? UUID.randomUUID() : null;
        lastEmittedTick = -1;
        nextLookMayBeForced = false;
        onReset();
    }

    @Override
    protected void onReset() {
        if (frames != null) {
            Arrays.fill(frames, null);
        }
        lastClosedTick = -1;
        clearFrame();
    }

    private void clearFrame() {
        looks = 0;
        attacks = 0;
        anchor = null;
    }

    private boolean stable(long now) {
        return !isExempt() && !player.vehicle().inVehicle() && !player.combatMitigated(now)
                && (teleports == null || !teleports.hasPending());
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (frames != null && !event.isCancelled()
                && (event.getPacketType() == PacketType.Play.Server.PLAYER_ROTATION
                || event.getPacketType() == PacketType.Play.Server.PLAYER_POSITION_AND_LOOK)) {
            // Treat any possible server-originated look as a boundary. It is fine to lose a
            // research sample if a later listener cancels the correction.
            onReset();
            nextLookMayBeForced = true;
        }
    }

    @Override
    public void onRotation(LookChange change) {
        if (frames == null || !player.tickEndMode()) {
            return;
        }
        if (change.teleport() || !stable(change.timestampNanos())) {
            onReset();
            return;
        }
        if (looks == 0) {
            safeLook = !nextLookMayBeForced && normalAngles(change.fromYaw(), change.fromPitch())
                    && normalAngles(change.toYaw(), change.toPitch())
                    && Math.abs(change.deltaYaw()) < 180.0f;
            yaw = change.wrappedDeltaYaw();
            pitch = change.deltaPitch();
        }
        nextLookMayBeForced = false;
        looks = Math.min(2, looks + 1);
    }

    private static boolean normalAngles(float yaw, float pitch) {
        // Reject the pitch clamp and very large yaw values with poor float precision.
        return Math.abs(yaw) < AimCheck.MAX_JUDGED_YAW && Math.abs(pitch) < AimCheck.PITCH_CLAMP;
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (frames == null || !attack.attacked()) {
            return;
        }
        if (!stable(attack.timestampNanos())) {
            onReset();
            return;
        }
        boolean explicit = player.tickEndMode();
        if (explicit) {
            if (attacks == 0) {
                attackTarget = attack.entityId();
            }
            attacks = Math.min(2, attacks + 1);
            if (anchor != null) {
                return;
            }
        } else if (lastEmittedTick == player.clientTicks()) {
            return;
        }

        double yawMiss = yawMiss(attack.entityId());
        if (!Double.isFinite(yawMiss)) {
            return;
        }
        if (!explicit) {
            emit(player.clientTicks(), Status.NO_TICK_END, yawMiss, CenterLook.NONE, List.of());
            return;
        }
        anchor = new Anchor(attack.entityId(), yawMiss, looks > 0);
    }

    private double yawMiss(int entity) {
        NearbyPlayers tracked = player.component(trackedKey);
        int index = tracked.indexOf(entity);
        var movement = player.movement();
        if (index < 0 || !tracked.isPlayer(index) || tracked.scaled(index)
                || !movement.positionKnown() || !movement.rotationKnown()
                || !normalAngles(movement.yaw(), movement.pitch())) {
            return Double.NaN;
        }
        double dx = tracked.x(index) - movement.x();
        double dz = tracked.z(index) - movement.z();
        double distance = Math.hypot(dx, dz);
        double radius = Math.sqrt(2.0) * tracked.halfWidth(index);
        if (!(radius > 0.0 && distance > radius && distance <= 6.0)) {
            return Double.NaN;
        }
        // Attack-time horizontal allowance only; not a verdict about the ray or the v2 window.
        return KillauraModel.yawMiss(movement.yaw(), Math.toDegrees(Math.atan2(-dx, dz)),
                Math.toDegrees(Math.asin(radius / distance)));
    }

    @Override
    public void onClientTick() {
        if (frames == null || !player.tickEndMode()) {
            return;
        }
        long now = player.context().time().nanoTime();
        if (!stable(now)) {
            onReset();
            return;
        }
        long tick = player.clientTicks() - 1; // the pipeline increments the counter before dispatch
        long elapsed = now - lastBoundaryNanos;
        boolean timed = lastClosedTick >= 0 && tick == lastClosedTick + 1
                && elapsed >= MIN_TICK_NANOS && elapsed <= MAX_TICK_NANOS;
        frames[Math.floorMod(tick, WINDOW)] = new Frame(tick, timed, looks, safeLook, yaw, pitch, attacks, attackTarget, anchor);
        lastClosedTick = tick;
        lastBoundaryNanos = now;
        clearFrame();

        Frame center = frame(tick - SIDE);
        if (center != null && center.anchor() != null && center.tick() > lastEmittedTick) {
            finish(center);
        }
    }

    private Frame frame(long tick) {
        Frame frame = frames[Math.floorMod(tick, WINDOW)];
        return frame != null && frame.tick() == tick ? frame : null;
    }

    private void finish(Frame center) {
        long tick = center.tick();
        double miss = center.anchor().yawMiss();
        List<Look> samples = new ArrayList<>(WINDOW);
        for (int offset = -SIDE; offset <= SIDE; offset++) {
            Frame frame = frame(tick + offset);
            Status issue = issue(frame, center.anchor().target());
            if (issue != Status.COMPLETE) {
                emit(tick, issue, miss, CenterLook.NONE, List.of());
                return;
            }
            if (frame.looks() == 1) {
                samples.add(new Look(offset, frame.yaw(), frame.pitch()));
            }
        }
        CenterLook order = center.looks() == 0 ? CenterLook.NONE
                : center.anchor().lookBefore() ? CenterLook.BEFORE_ATTACK : CenterLook.AFTER_ATTACK;
        emit(tick, Status.COMPLETE, miss, order, samples);
    }

    private static Status issue(Frame frame, int target) {
        if (frame == null || !frame.timed()) {
            return Status.TIMING_GAP;
        }
        if (frame.attacks() > 1) {
            return Status.MULTIPLE_ATTACKS;
        }
        if (frame.attacks() == 1 && frame.attackTarget() != target) {
            return Status.TARGET_SWITCH;
        }
        if (frame.looks() > 1) {
            return Status.MULTIPLE_LOOKS;
        }
        if (frame.looks() == 1 && !frame.safeLook()) {
            return Status.UNSAFE_LOOK;
        }
        return Status.COMPLETE;
    }

    private void emit(long tick, Status status, double yawMiss, CenterLook order, List<Look> samples) {
        lastEmittedTick = tick;
        capture.accept(new RotationTrace(session, player.clientVersion().getProtocolVersion(), tick, status, yawMiss, order, samples));
    }
}
