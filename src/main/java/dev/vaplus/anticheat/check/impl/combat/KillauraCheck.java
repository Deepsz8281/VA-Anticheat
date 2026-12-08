package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.check.impl.movement.NoSlowCheck;
import dev.vaplus.anticheat.check.impl.world.FreecamCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.player.state.PoseState;

import java.util.List;

/**
 * Killaura: attacks a vanilla client cannot send.
 *
 * <p>{@code angle}: the angle between the look direction the client itself sent and the direction
 * to the target's hitbox centre. Vanilla needs the crosshair on the hitbox (roughly ±45° for a close
 * target, less for a far one); a killaura that attacks everything in range ignores the rotation. The
 * default limit (75°) is deliberately generous: 180° mouse flicks exist, so it needs three aligned
 * samples before it flags. The limit applies to the angle beyond the target's hitbox (its bounding
 * sphere seen from the eye), so a crosshair on the edge of a close target is not read as off-target.
 * Vanilla picks the crosshair target with the <em>current</em> mouse rotation, which reaches the
 * server only with the next movement packet (a flick and a click in one frame): an attack that looks
 * off-target is therefore judged again with the next rotation, and only the better of the two counts.
 * The eye is taken at the pose's height and at the crawling height (0.4, pose not tracked), both
 * scaled by the {@code scale} attribute.
 *
 * <p><b>Rotating auras</b> (Meteor's KillAura rotates by default, so the angle above is always small):
 * <ul>
 *   <li>{@code rotation-lock}: at the attack, the rotation the client sent points exactly at the
 *       target: yaw within {@code lock-yaw-degrees} of the direction to the target's centre axis and
 *       pitch within {@code lock-pitch-degrees} of its feet, body centre or eyes (the aim points auras
 *       offer). The client aims at the target as it renders it, so the error is the minimum over the
 *       target's recent tracked path (interpolated segments) seen from the current and the previous
 *       eye, limited to the ticks the client can still be rendering (round trip + interpolation), so a
 *       strafing target's whole path does not offer every yaw. {@code lock-min-attacks} of the last {@code lock-window} attacks (from
 *       {@code lock-min-distance} blocks) locked is a violation of its own (the window is its buffer). A crosshair lands
 *       somewhere on the body; on one of three exact points several times in a row it does not.</li>
 *   <li>{@code cooldown-timing} (1.21.2+): auras attack on the first tick the attack cooldown is full.
 *       The interval since the last cooldown reset (attack, swing or slot change) is compared with
 *       the cooldown of the held weapon ({@code 20 / attack_speed}); {@code timing-window} attacks in
 *       a row whose intervals all fall on one value next to the cooldown (at most one tick later),
 *       {@code timing-min-exact} of them on that exact value, are one window; {@code TIMING_WINDOWS}
 *       windows in a row are a violation (the windows are its buffer). Only
 *       weapons with a cooldown of at least {@code MIN_TIMED_COOLDOWN} ticks are judged (fists and
 *       fast weapons attack on every click anyway).</li>
 * </ul>
 * {@link AimCheck} still judges how the rotations are produced (mouse grid, snap-backs); this check
 * judges what they point at and when the attacks happen.
 *
 * <p>{@code multi-target}: attacks on two <em>different</em> entities within one client tick.
 * Vanilla resolves the crosshair target once per tick, so every click queued in that tick hits the
 * same entity; switching targets inside a tick is the multi-aura signature. It needs the exact tick
 * boundary of 1.21.2+ clients (tick-end packet) and is skipped for older ones.
 *
 * <p>{@code item-use} (Multitask, AutoEat/AutoGap + aura, shield + aura): vanilla discards every
 * attack key press while an item is in use ({@code MinecraftClient#handleInputEvents}). The use is
 * proven by the server's own "hand active" flag (see {@link NoSlowCheck}), counted once the client
 * acknowledged it. Because eating can end on the client a moment before the server notices, the
 * attack is only judged if the server still sees the same use {@code item-use-confirm-ticks} client
 * ticks later; release, slot change or the server ending the use discard it.
 *
 * <p>{@code container} (GuiMove + aura): attacking while a server-opened container screen is open.
 * A screen swallows mouse clicks; the open only counts after the client acknowledged it, every close
 * (either direction) ends it at once. The player's own inventory sends no open packet and is not
 * judged.
 *
 * <p>{@code no-swing}: 1.21.2+ clients always send the arm swing right after the attack in the same
 * tick; an attack without swing before the tick ends is a packet-level attack (NoSwing, crystal
 * auras with swing disabled).
 *
 * <p>Targets behind the attacker are included by construction ({@code acos} is symmetric), which is
 * exactly the multi-aura signature. Unknown targets and close-range hits never judge the angle.
 */
public final class KillauraCheck extends Check
        implements CombatCheck, PacketCheck, OutboundPacketCheck, ClientTickCheck {

    public static final double DEFAULT_MAX_ANGLE = 75.0;
    public static final double DEFAULT_MAX_DISTANCE = 6.0;
    public static final double MIN_DISTANCE = 0.5;
    public static final int DEFAULT_ITEM_USE_CONFIRM_TICKS = 3;
    static final double ITEM_USE_WEIGHT = 1.5;
    static final double CONTAINER_WEIGHT = 1.5;
    static final double NO_SWING_WEIGHT = 1.0;
    /** Consecutive perfect timing windows that are one violation. */
    static final int TIMING_WINDOWS = 2;
    public static final double DEFAULT_LOCK_YAW_DEGREES = 0.3;
    public static final double DEFAULT_LOCK_PITCH_DEGREES = 0.5;
    public static final int DEFAULT_LOCK_WINDOW = 8;
    public static final int DEFAULT_LOCK_MIN_ATTACKS = 5;
    public static final double DEFAULT_LOCK_MIN_DISTANCE = 1.0;
    public static final int DEFAULT_TIMING_WINDOW = 10;
    public static final int DEFAULT_TIMING_MIN_EXACT = 8;
    /** Cooldowns shorter than this (ticks) are not timed: humans can hit them on every click. */
    static final int MIN_TIMED_COOLDOWN = 10;
    static final int LOCK_HISTORY = 20;
    static final int LOCK_SEGMENT_STEPS = 4;
    static final double LOCK_MAX_DISTANCE = 6.5;
    /** Eye height as a fraction of the box height (1.62 / 1.8; mobs are close to it). */
    static final double EYE_FRACTION = 0.9;
    /** Eye height of the swimming, gliding and crawling poses. */
    static final double LOW_EYE_HEIGHT = 0.4;
    /** Half the width of a player hitbox. */
    static final double HALF_WIDTH = 0.3;
    /** Client ticks of entity interpolation (and one of slack) on top of the round trip. */
    static final int LOCK_RENDER_TICKS = 4;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("killaura", CheckCategory.COMBAT)
            .displayName("Killaura")
            .description("Attacks outside the look direction, while using items, in GUIs or without swing")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(8.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT)
            .build();

    private final ComponentKey<NearbyPlayers> trackedKey;
    private final double[] look = new double[3];

    private double maxAngle = DEFAULT_MAX_ANGLE;
    private double maxDistance = DEFAULT_MAX_DISTANCE;
    private boolean checkMultiTarget = true;
    private boolean checkItemUse = true;
    private boolean checkContainer = true;
    private boolean checkNoSwing = true;
    private int itemUseConfirmTicks = DEFAULT_ITEM_USE_CONFIRM_TICKS;
    private boolean checkRotationLock = true;
    private double lockYawDegrees = DEFAULT_LOCK_YAW_DEGREES;
    private double lockPitchDegrees = DEFAULT_LOCK_PITCH_DEGREES;
    private int lockWindow = DEFAULT_LOCK_WINDOW;
    private int lockMinAttacks = DEFAULT_LOCK_MIN_ATTACKS;
    private double lockMinDistance = DEFAULT_LOCK_MIN_DISTANCE;
    private boolean checkCooldownTiming = true;
    private int timingWindow = DEFAULT_TIMING_WINDOW;
    private int timingMinExact = DEFAULT_TIMING_MIN_EXACT;

    // rotation-lock: path of the current target and the outcome window
    private int lockTarget = -1;
    private final double[] pathX = new double[LOCK_HISTORY];
    private final double[] pathY = new double[LOCK_HISTORY];
    private final double[] pathZ = new double[LOCK_HISTORY];
    private final double[] pathHeight = new double[LOCK_HISTORY];
    private int pathHead;
    private int pathSize;
    private final boolean[] lockOutcomes = new boolean[32];
    private int lockHead;
    private int lockSize;
    private int lockedCount;
    private double bestLockError;

    // cooldown-timing: last cooldown reset and the interval window
    private long lastResetTick = Long.MIN_VALUE / 2;
    private final int[] intervals = new int[32];
    private int intervalCount;
    private int timingWindows;

    private long lastAttackTick = -1L;
    private int lastAttackEntity;

    // item use (server "hand active" flag, acknowledged)
    private int useEpoch;
    private boolean usingConfirmed;
    private int pendingUseEpoch = -1;
    private int pendingUseTicks;
    private int pendingUseEntity;

    // server-opened container
    private int containerEpoch;
    private boolean containerOpen;

    // angle: an off-target attack waiting for the next rotation
    private boolean anglePending;
    private int pendingAngleEntity;
    private double pendingAngle;
    private double pendingDistance;
    private double pendingAllowance;
    private final double[] pendingEyeY = new double[2];
    private double pendingDx;
    private double pendingTargetY;
    private double pendingDz;

    // swing after attack (tick-end clients)
    private boolean awaitingSwing;
    private int awaitingSwingEntity;

    public KillauraCheck(PlayerData player, ComponentKey<NearbyPlayers> trackedKey) {
        super(player, DESCRIPTOR);
        this.trackedKey = trackedKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        maxAngle = Math.min(180.0, CombatOptions.positive(options, "max-angle", DEFAULT_MAX_ANGLE));
        maxDistance = CombatOptions.positive(options, "max-distance", DEFAULT_MAX_DISTANCE);
        checkMultiTarget = options.getBoolean("check-multi-target", true);
        checkItemUse = options.getBoolean("check-item-use", true);
        checkContainer = options.getBoolean("check-container", true);
        checkNoSwing = options.getBoolean("check-no-swing", true);
        itemUseConfirmTicks = Math.min(40,
                CombatOptions.atLeast(options, "item-use-confirm-ticks", DEFAULT_ITEM_USE_CONFIRM_TICKS, 1));
        checkRotationLock = options.getBoolean("check-rotation-lock", true);
        lockYawDegrees = Math.min(5.0, CombatOptions.positive(options, "lock-yaw-degrees", DEFAULT_LOCK_YAW_DEGREES));
        lockPitchDegrees = Math.min(5.0,
                CombatOptions.positive(options, "lock-pitch-degrees", DEFAULT_LOCK_PITCH_DEGREES));
        lockWindow = Math.min(lockOutcomes.length,
                CombatOptions.atLeast(options, "lock-window", DEFAULT_LOCK_WINDOW, 2));
        lockMinAttacks = Math.min(lockWindow,
                CombatOptions.atLeast(options, "lock-min-attacks", DEFAULT_LOCK_MIN_ATTACKS, 2));
        lockMinDistance = CombatOptions.positive(options, "lock-min-distance", DEFAULT_LOCK_MIN_DISTANCE);
        checkCooldownTiming = options.getBoolean("check-cooldown-timing", true);
        timingWindow = Math.min(intervals.length,
                CombatOptions.atLeast(options, "timing-window", DEFAULT_TIMING_WINDOW, 4));
        timingMinExact = Math.min(timingWindow,
                CombatOptions.atLeast(options, "timing-min-exact", DEFAULT_TIMING_MIN_EXACT, 2));
        clearLock();
        intervalCount = 0;
    }

    @Override
    protected void onReset() {
        lastAttackTick = -1L;
        anglePending = false;
        stopUsing();
        closeContainer();
        awaitingSwing = false;
        lockTarget = -1;
        pathSize = 0;
        clearLock();
        intervalCount = 0;
        timingWindows = 0;
        lastResetTick = Long.MIN_VALUE / 2;
    }

    // ---- state tracking ------------------------------------------------------------------------

    @Override
    public void onPacketSend(PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.ENTITY_METADATA) {
            if (!checkItemUse || event.getUser() == null) {
                return;
            }
            int own = event.getUser().getEntityId();
            WrapperPlayServerEntityMetadata packet = new WrapperPlayServerEntityMetadata(event);
            if (own <= 0 || packet.getEntityId() != own) {
                return;
            }
            for (EntityData<?> data : packet.getEntityMetadata()) {
                if (data.getIndex() == NoSlowCheck.LIVING_FLAGS_INDEX && data.getValue() instanceof Number value) {
                    onUsingFlag((value.intValue() & NoSlowCheck.USING_ITEM_BIT) != 0, event.getTasksAfterSend());
                }
            }
        } else if (type == PacketType.Play.Server.OPEN_WINDOW) {
            if (checkContainer) {
                onContainerOpened(event.getTasksAfterSend());
            }
        } else if (type == PacketType.Play.Server.CLOSE_WINDOW) {
            closeContainer();
        } else if (type == PacketType.Play.Server.RESPAWN || type == PacketType.Play.Server.JOIN_GAME) {
            stopUsing();
            closeContainer();
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.ANIMATION) {
            onSwing();
            onCooldownReset();
        } else if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            closeContainer();
        } else if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            stopUsing();
            onCooldownReset();
            // A new weapon: its cooldown differs, earlier intervals say nothing about it.
            intervalCount = 0;
        } else if (type == PacketType.Play.Client.PLAYER_DIGGING && (usingConfirmed || pendingUseEpoch >= 0)
                && new WrapperPlayClientPlayerDigging(event).getAction() == DiggingAction.RELEASE_USE_ITEM) {
            stopUsing();
        }
    }

    /** Server set or cleared the own "hand active" flag; setting counts once acknowledged. */
    void onUsingFlag(boolean using, List<Runnable> tasksAfterSend) {
        if (!using) {
            stopUsing();
            return;
        }
        if (usingConfirmed) {
            return;
        }
        int generation = ++useEpoch;
        player.acks().bracket(tasksAfterSend, null, () -> {
            if (generation == useEpoch) {
                usingConfirmed = true;
            }
        });
    }

    /** Server opened a container; it counts once the client acknowledged it. */
    void onContainerOpened(List<Runnable> tasksAfterSend) {
        int generation = ++containerEpoch;
        containerOpen = false;
        player.acks().bracket(tasksAfterSend, null, () -> {
            if (generation == containerEpoch) {
                containerOpen = true;
            }
        });
    }

    void onSwing() {
        awaitingSwing = false;
    }

    private void stopUsing() {
        useEpoch++;
        usingConfirmed = false;
        pendingUseEpoch = -1;
    }

    private void closeContainer() {
        containerEpoch++;
        containerOpen = false;
    }

    /** A swing (at an entity or at air) or a slot change resets the vanilla attack cooldown. */
    void onCooldownReset() {
        lastResetTick = player.clientTicks();
    }

    @Override
    public void onClientTick() {
        recordLockPath();
        resolvePendingAngle();
        if (awaitingSwing) {
            awaitingSwing = false;
            if (checkNoSwing && player.tickEndMode() && !isExempt()) {
                flag(NO_SWING_WEIGHT, "no-swing entity=" + awaitingSwingEntity);
            }
        }
        if (pendingUseEpoch >= 0) {
            if (pendingUseEpoch != useEpoch || !usingConfirmed) {
                pendingUseEpoch = -1;
            } else if (++pendingUseTicks >= itemUseConfirmTicks) {
                pendingUseEpoch = -1;
                flag(ITEM_USE_WEIGHT, "item-use entity=" + pendingUseEntity);
            }
        }
    }

    // ---- attacks -------------------------------------------------------------------------------

    @Override
    public void onAttack(EntityAttack attack) {
        if (!attack.attacked()) {
            return;
        }
        long tick = player.clientTicks();
        boolean switchedInTick = tick == lastAttackTick && attack.entityId() != lastAttackEntity;
        lastAttackTick = tick;
        lastAttackEntity = attack.entityId();
        if (isExempt()) {
            lowerBuffer();
            return;
        }
        if (checkCooldownTiming && player.tickEndMode()) {
            cooldownTiming(tick);
        }
        // The attack itself resets the cooldown (the swing that follows does it again, same tick).
        lastResetTick = tick;
        if (checkRotationLock && !player.vehicle().inVehicle()) {
            rotationLock(attack.entityId());
        }
        if (checkNoSwing && player.tickEndMode()) {
            awaitingSwing = true;
            awaitingSwingEntity = attack.entityId();
        }
        if (checkItemUse && usingConfirmed && pendingUseEpoch < 0) {
            pendingUseEpoch = useEpoch;
            pendingUseTicks = 0;
            pendingUseEntity = attack.entityId();
        }
        if (checkContainer && containerOpen) {
            flag(CONTAINER_WEIGHT, "container entity=" + attack.entityId());
            return;
        }
        if (switchedInTick && checkMultiTarget && player.tickEndMode()) {
            // Impossible for a vanilla client, so one occurrence weighs as much as two bad angles.
            flag(2.0, "multi-target entity=" + attack.entityId() + " tick=" + tick);
            return;
        }
        NearbyPlayers tracked = player.component(trackedKey);
        int index = tracked.indexOf(attack.entityId());
        MovementState movement = player.movement();
        if (index < 0 || !movement.positionKnown() || !movement.rotationKnown()) {
            lowerBuffer();
            return;
        }
        PoseState pose = player.pose();
        double scale = player.attributes().scale();
        double poseEye = pose.swimming() || pose.gliding() ? LOW_EYE_HEIGHT
                : pose.sneaking() ? FreecamCheck.SNEAKING_EYE_HEIGHT : FreecamCheck.STANDING_EYE_HEIGHT;
        double[] eyes = {movement.y() + poseEye * scale, movement.y() + LOW_EYE_HEIGHT * scale};
        double targetY = tracked.centerY(index);
        double dx = tracked.x(index) - movement.x();
        double dz = tracked.z(index) - movement.z();
        double centerDy = targetY - eyes[0];
        double distance = Math.sqrt(dx * dx + centerDy * centerDy + dz * dz);
        if (distance < MIN_DISTANCE || distance > maxDistance) {
            lowerBuffer();
            return;
        }
        double height = tracked.height(index);
        double radius = Math.sqrt(2.0 * HALF_WIDTH * HALF_WIDTH + height * height / 4.0);
        double allowance = Math.toDegrees(Math.asin(Math.min(1.0, radius / distance)));
        double angle = angle(movement.yaw(), movement.pitch(), dx, dz, targetY, eyes);
        if (debugging()) {
            debug("entity=" + attack.entityId() + " angle=" + CombatOptions.number(angle)
                    + " allowance=" + CombatOptions.number(allowance)
                    + " limit=" + CombatOptions.number(maxAngle) + " distance="
                    + CombatOptions.number(distance) + " buffer=" + CombatOptions.number(buffer()));
        }
        // a sample still waiting for its next rotation did not get one: judge it as it is
        resolvePendingAngle();
        if (angle - allowance <= maxAngle) {
            lowerBuffer();
            return;
        }
        anglePending = true;
        pendingAngleEntity = attack.entityId();
        pendingAngle = angle;
        pendingDistance = distance;
        pendingAllowance = allowance;
        pendingEyeY[0] = eyes[0];
        pendingEyeY[1] = eyes[1];
        pendingDx = dx;
        pendingTargetY = targetY;
        pendingDz = dz;
    }

    /** Smallest angle between the look direction and the target centre over the eye candidates. */
    private double angle(float yaw, float pitch, double dx, double dz, double targetY, double[] eyes) {
        FreecamCheck.direction(yaw, pitch, look);
        double best = 180.0;
        for (double eyeY : eyes) {
            double dy = targetY - eyeY;
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length < 1.0e-6) {
                return 0.0;
            }
            double dot = (dx * look[0] + dy * look[1] + dz * look[2]) / length;
            best = Math.min(best, Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, dot)))));
        }
        return best;
    }

    /**
     * Judges the off-target attack held back for the next rotation: the better of the rotation at the
     * attack and the one that arrived since counts (vanilla picked the target with the newer one).
     */
    private void resolvePendingAngle() {
        if (!anglePending) {
            return;
        }
        anglePending = false;
        MovementState movement = player.movement();
        double angle = pendingAngle;
        if (movement.rotationKnown()) {
            angle = Math.min(angle, angle(movement.yaw(), movement.pitch(), pendingDx, pendingDz,
                    pendingTargetY, pendingEyeY));
        }
        if (angle - pendingAllowance > maxAngle && !isExempt()) {
            flag(1.0, "entity=" + pendingAngleEntity
                    + " angle=" + CombatOptions.number(angle)
                    + " allowance=" + CombatOptions.number(pendingAllowance)
                    + " limit=" + CombatOptions.number(maxAngle)
                    + " distance=" + CombatOptions.number(pendingDistance));
        } else {
            lowerBuffer();
        }
    }

    // ---- rotation-lock --------------------------------------------------------------------------

    private void recordLockPath() {
        if (lockTarget < 0) {
            return;
        }
        NearbyPlayers tracked = player.component(trackedKey);
        int index = tracked.indexOf(lockTarget);
        if (index < 0) {
            lockTarget = -1;
            pathSize = 0;
            return;
        }
        int slot = (pathHead + pathSize) % LOCK_HISTORY;
        if (pathSize == LOCK_HISTORY) {
            pathHead = (pathHead + 1) % LOCK_HISTORY;
        } else {
            pathSize++;
        }
        pathX[slot] = tracked.x(index);
        pathY[slot] = tracked.y(index);
        pathZ[slot] = tracked.z(index);
        pathHeight[slot] = tracked.height(index);
    }

    void rotationLock(int entityId) {
        NearbyPlayers tracked = player.component(trackedKey);
        int index = tracked.indexOf(entityId);
        MovementState movement = player.movement();
        if (index < 0 || !movement.positionKnown() || !movement.rotationKnown()) {
            return;
        }
        if (entityId != lockTarget) {
            // New target: its path starts now; the window keeps counting across targets.
            lockTarget = entityId;
            pathHead = 0;
            pathSize = 0;
            return;
        }
        double horizontal = Math.hypot(tracked.x(index) - movement.x(), tracked.z(index) - movement.z());
        if (horizontal < lockMinDistance || horizontal > LOCK_MAX_DISTANCE) {
            return;
        }
        double eyeHeight = player.pose().sneaking()
                ? FreecamCheck.SNEAKING_EYE_HEIGHT : FreecamCheck.STANDING_EYE_HEIGHT;
        eyeHeight *= player.attributes().scale();
        float yaw = movement.yaw();
        float pitch = movement.pitch();
        double error = Math.min(
                pathLockError(movement.x(), movement.y() + eyeHeight, movement.z(), yaw, pitch, tracked, index),
                pathLockError(movement.lastX(), movement.lastY() + eyeHeight, movement.lastZ(), yaw, pitch,
                        tracked, index));
        boolean locked = error <= 1.0;
        pushLock(locked, error);
        if (debugging()) {
            debug("rotation-lock entity=" + entityId + " error=" + CombatOptions.number(error)
                    + " locked=" + lockedCount + "/" + lockSize);
        }
        if (lockSize >= lockWindow && lockedCount >= lockMinAttacks) {
            String details = "rotation-lock entity=" + entityId + " locked=" + lockedCount + "/" + lockSize
                    + " best=" + CombatOptions.number(bestLockError);
            clearLock();
            direct(details);
        }
    }

    /**
     * Smallest normalised lock error over the target's path (current spot plus interpolated segments):
     * {@code max(yawError / lock-yaw, pitchError / lock-pitch)} with the pitch error to the nearest of
     * the three aim points. {@code <= 1} means locked.
     */
    private double pathLockError(double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                                 NearbyPlayers tracked, int index) {
        double best = lockError(eyeX, eyeY, eyeZ, yaw, pitch,
                tracked.x(index), tracked.y(index), tracked.z(index), tracked.height(index));
        double prevX = tracked.x(index);
        double prevY = tracked.y(index);
        double prevZ = tracked.z(index);
        // only what the client can still be rendering: one round trip plus the interpolation ticks
        long rtt = player.acks().smoothedRttMillis();
        int oldest = rtt < 0 ? 0
                : Math.max(0, pathSize - (int) Math.min(LOCK_HISTORY, (rtt + 49) / 50 + LOCK_RENDER_TICKS));
        for (int i = pathSize - 1; i >= oldest; i--) {
            int slot = (pathHead + i) % LOCK_HISTORY;
            double x = pathX[slot];
            double y = pathY[slot];
            double z = pathZ[slot];
            for (int step = 0; step < LOCK_SEGMENT_STEPS; step++) {
                double t = (double) step / LOCK_SEGMENT_STEPS;
                double error = lockError(eyeX, eyeY, eyeZ, yaw, pitch,
                        x + (prevX - x) * t, y + (prevY - y) * t, z + (prevZ - z) * t, pathHeight[slot]);
                if (error < best) {
                    best = error;
                }
            }
            prevX = x;
            prevY = y;
            prevZ = z;
        }
        return best;
    }

    private double lockError(double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                             double feetX, double feetY, double feetZ, double height) {
        double dx = feetX - eyeX;
        double dz = feetZ - eyeZ;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (horizontal < 1.0e-6) {
            return Double.MAX_VALUE;
        }
        double wantYaw = Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
        double yawError = Math.abs(AimCheck.wrap(yaw - wantYaw));
        double pitchError = Math.min(pitchError(pitch, feetY - eyeY, horizontal),
                Math.min(pitchError(pitch, feetY + height * 0.5 - eyeY, horizontal),
                        pitchError(pitch, feetY + height * EYE_FRACTION - eyeY, horizontal)));
        return Math.max(yawError / lockYawDegrees, pitchError / lockPitchDegrees);
    }

    private static double pitchError(float pitch, double dy, double horizontal) {
        return Math.abs(pitch + Math.toDegrees(Math.atan2(dy, horizontal)));
    }

    private void pushLock(boolean locked, double error) {
        if (lockSize == lockWindow) {
            if (lockOutcomes[lockHead]) {
                lockedCount--;
            }
            lockHead = (lockHead + 1) % lockWindow;
            lockSize--;
        }
        lockOutcomes[(lockHead + lockSize) % lockWindow] = locked;
        lockSize++;
        if (locked) {
            lockedCount++;
        }
        bestLockError = lockSize == 1 ? error : Math.min(bestLockError, error);
    }

    private void clearLock() {
        lockHead = 0;
        lockSize = 0;
        lockedCount = 0;
        bestLockError = 0.0;
    }

    // ---- cooldown-timing ------------------------------------------------------------------------

    /** Ticks until the vanilla attack cooldown is full again, or -1 when it is not judged. */
    int cooldownTicks() {
        AttributeState attributes = player.attributes();
        if (attributes.pending()) {
            return -1;
        }
        double speed = attributes.value(AttributeState.ATTACK_SPEED);
        if (!(speed > 0.0)) {
            return -1;
        }
        // getAttackStrengthScale(0.5) >= 1  <=>  ticks since reset >= 20 / speed - 0.5
        int ticks = (int) Math.ceil(20.0 / speed - 0.5);
        return ticks >= MIN_TIMED_COOLDOWN ? ticks : -1;
    }

    void cooldownTiming(long tick) {
        int cooldown = cooldownTicks();
        long since = tick - lastResetTick;
        if (cooldown < 0 || since <= 0 || since > 4L * cooldown) {
            intervalCount = 0;
            timingWindows = 0;
            return;
        }
        int offset = (int) since - cooldown;
        if (offset < -1 || offset > 2) {
            // Earlier than the cooldown allows (spam click) or clearly waiting: a human rhythm.
            intervalCount = 0;
            timingWindows = 0;
            return;
        }
        if (intervalCount == timingWindow) {
            System.arraycopy(intervals, 1, intervals, 0, timingWindow - 1);
            intervalCount--;
        }
        intervals[intervalCount++] = (int) since;
        if (intervalCount < timingWindow) {
            return;
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < intervalCount; i++) {
            min = Math.min(min, intervals[i]);
            max = Math.max(max, intervals[i]);
        }
        int exact = 0;
        for (int i = 0; i < intervalCount; i++) {
            if (intervals[i] == min) {
                exact++;
            }
        }
        if (max - min > 1 || exact < timingMinExact) {
            timingWindows = 0;
            return;
        }
        String details = "cooldown-timing interval=" + min + " cooldown=" + cooldown
                + " exact=" + exact + "/" + intervalCount + " windows=" + (timingWindows + 1);
        intervalCount = 0;
        if (++timingWindows < TIMING_WINDOWS) {
            if (debugging()) {
                debug(details);
            }
            return;
        }
        timingWindows = 0;
        direct(details);
    }

    /** Signals that aggregate many attacks themselves: their window is the buffer. */
    private void direct(String details) {
        if (debugging()) {
            debug(details);
        }
        violation(details);
    }

    private void flag(double weight, String details) {
        if (debugging()) {
            debug(details + " buffer=" + CombatOptions.number(buffer()));
        }
        if (raiseBuffer(weight)) {
            violation(details + " buffer=" + CombatOptions.number(buffer()));
            resetBuffer();
        }
    }
}
