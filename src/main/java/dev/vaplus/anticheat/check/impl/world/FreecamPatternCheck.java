package dev.vaplus.anticheat.check.impl.world;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.check.RotationCheck;
import dev.vaplus.anticheat.movement.LookChange;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.player.state.PoseState;
import dev.vaplus.anticheat.player.state.TrackedEffect;

/**
 * Freecam pattern: the body (position <em>and</em> head rotation) stays frozen while the client is
 * obviously being used.
 *
 * <p>With freecam the mouse turns the camera, not the head, and the movement keys fly the camera,
 * not the body. The server therefore sees a player whose yaw/pitch do not change at all. That alone
 * is also what an AFK player looks like, so the check combines it with signals:
 * <ul>
 *   <li><b>ghost-input</b> (1.21.2+ clients, flags): the player-input packet reports held movement
 *       keys for {@code ghost-input-ticks} ticks while the body is on the ground, does not move,
 *       does not collide horizontally, is not sneaking and is not slowed to a standstill. A vanilla
 *       client walks when it holds a movement key. Freecams that leave the key state on the player
 *       are caught here; freecams that clear it are not.</li>
 *   <li><b>activity</b> (bait only): chat, commands, hotbar switches, swings or item use while the
 *       rotation has been frozen for {@code min-frozen-ticks}. Normal for chatting players, so it
 *       never flags, it only places a bait.</li>
 *   <li><b>idle</b> (bait only): rotation frozen for {@code idle-bait-ticks}. A freecam user who only
 *       looks around sends nothing else; a bait costs one block packet, so idle players get one too.</li>
 *   <li><b>snap</b> (bait only): the first rotation after a long freeze turns by at least
 *       {@code snap-yaw}/{@code snap-pitch} degrees in one packet, as freecams that copy the camera
 *       rotation onto the body when they are switched off do.</li>
 * </ul>
 * Baits are placed through {@link FreecamBaitCheck}, which is what turns these weak signals into
 * evidence. The check is experimental; all numbers are TUNING values.
 */
public final class FreecamPatternCheck extends Check implements ClientTickCheck, PositionCheck, RotationCheck, PacketCheck {

    public static final int DEFAULT_MIN_FROZEN_TICKS = 60;
    public static final int DEFAULT_IDLE_BAIT_TICKS = 200;
    public static final int DEFAULT_GHOST_INPUT_TICKS = 40;
    public static final int DEFAULT_MIN_ACTIVITY = 2;
    public static final double DEFAULT_SNAP_YAW = 90.0;
    public static final double DEFAULT_SNAP_PITCH = 60.0;
    /** Ticks between two bait attempts in the same frozen phase when no position was found. */
    static final int RETRY_TICKS = 100;
    /** Below this movement-speed attribute the player cannot walk (frozen by a plugin). */
    static final double MIN_WALK_SPEED = 1.0E-3;
    /** Slowness VII and above stops walking completely. */
    static final int STANDSTILL_SLOWNESS_LEVEL = 7;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("freecam-pattern", CheckCategory.WORLD)
            .displayName("FreecamPattern")
            .description("Frozen head rotation and body while movement keys are held")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.WORLD)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(6.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.VEHICLE)
            .build();

    private int minFrozenTicks = DEFAULT_MIN_FROZEN_TICKS;
    private int idleBaitTicks = DEFAULT_IDLE_BAIT_TICKS;
    private int ghostInputTicks = DEFAULT_GHOST_INPUT_TICKS;
    private int minActivity = DEFAULT_MIN_ACTIVITY;
    private double snapYaw = DEFAULT_SNAP_YAW;
    private double snapPitch = DEFAULT_SNAP_PITCH;
    private boolean checkGhostInput = true;
    private boolean bait = true;
    private boolean idleBait = true;

    private int frozenTicks;
    private int stillTicks;
    private int ghostTicks;
    private int activity;
    private boolean baitedThisPhase;
    private int nextBaitAttempt;

    private FreecamBaitCheck baitCheck;
    private boolean baitResolved;

    public FreecamPatternCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        minFrozenTicks = VisibilityOptions.atLeast(options, "min-frozen-ticks", DEFAULT_MIN_FROZEN_TICKS, 20);
        idleBaitTicks = VisibilityOptions.atLeast(options, "idle-bait-ticks", DEFAULT_IDLE_BAIT_TICKS, 20);
        ghostInputTicks = VisibilityOptions.atLeast(options, "ghost-input-ticks", DEFAULT_GHOST_INPUT_TICKS, 10);
        minActivity = VisibilityOptions.atLeast(options, "min-activity", DEFAULT_MIN_ACTIVITY, 1);
        snapYaw = VisibilityOptions.positive(options, "snap-yaw", DEFAULT_SNAP_YAW);
        snapPitch = VisibilityOptions.positive(options, "snap-pitch", DEFAULT_SNAP_PITCH);
        checkGhostInput = options.getBoolean("check-ghost-input", true);
        bait = options.getBoolean("bait", true);
        idleBait = options.getBoolean("idle-bait", true);
    }

    @Override
    protected void onReset() {
        resetPhase();
        stillTicks = 0;
    }

    @Override
    public void onClientTick() {
        MovementState movement = player.movement();
        PoseState pose = player.pose();
        if (isExempt() || !movement.positionKnown() || !movement.rotationKnown()
                || pose.gliding() || pose.swimming()) {
            resetPhase();
            stillTicks = 0;
            return;
        }
        if (frozenTicks < Integer.MAX_VALUE) {
            frozenTicks++;
        }
        if (stillTicks < Integer.MAX_VALUE) {
            stillTicks++;
        }

        if (checkGhostInput) {
            tickGhostInput(movement, pose);
        }

        if (bait && !baitedThisPhase && frozenTicks >= nextBaitAttempt) {
            if (frozenTicks >= minFrozenTicks && activity >= minActivity) {
                tryBait("activity=" + activity + " frozen=" + frozenTicks);
            } else if (idleBait && frozenTicks >= idleBaitTicks) {
                tryBait("idle frozen=" + frozenTicks);
            }
        }
    }

    private void tickGhostInput(MovementState movement, PoseState pose) {
        boolean walking = pose.inputKnown()
                && (pose.forwardImpulse() != 0 || pose.strafeImpulse() != 0)
                && !pose.shift()
                && movement.onGround()
                && !movement.horizontalCollision()
                && stillTicks >= 2
                && canWalk();
        if (!walking) {
            if (ghostTicks > 0) {
                ghostTicks = 0;
                lowerBuffer();
            }
            return;
        }
        ghostTicks++;
        if (ghostTicks < ghostInputTicks) {
            return;
        }
        ghostTicks = 0;
        String details = "ghost-input ticks=" + ghostInputTicks + " frozen=" + frozenTicks
                + " forward=" + pose.forwardImpulse() + " strafe=" + pose.strafeImpulse();
        if (debugging()) {
            debug(details + " buffer=" + VisibilityOptions.number(buffer()));
        }
        if (bait) {
            tryBait("ghost-input");
        }
        if (raiseBuffer(1.0)) {
            violation(details);
            resetBuffer();
        }
    }

    @Override
    public void onRotation(LookChange update) {
        if (update.teleport()) {
            return;
        }
        float yaw = update.wrappedDeltaYaw();
        float pitch = update.deltaPitch();
        if (yaw == 0.0f && pitch == 0.0f) {
            return;
        }
        if (frozenTicks >= minFrozenTicks && (Math.abs(yaw) >= snapYaw || Math.abs(pitch) >= snapPitch)) {
            if (debugging()) {
                debug("snap after frozen=" + frozenTicks + " yaw=" + VisibilityOptions.number(yaw)
                        + " pitch=" + VisibilityOptions.number(pitch));
            }
            if (bait) {
                tryBait("snap yaw=" + VisibilityOptions.number(yaw) + " frozen=" + frozenTicks);
            }
        }
        resetPhase();
    }

    @Override
    public void onPosition(MovementUpdate update) {
        if (update.teleport()) {
            resetPhase();
            stillTicks = 0;
            return;
        }
        if (update.deltaX() != 0.0 || update.deltaY() != 0.0 || update.deltaZ() != 0.0) {
            stillTicks = 0;
            ghostTicks = 0;
            resetPhase();
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (frozenTicks < minFrozenTicks / 2) {
            return;
        }
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.CHAT_MESSAGE
                || type == PacketType.Play.Client.CHAT_COMMAND
                || type == PacketType.Play.Client.CHAT_COMMAND_UNSIGNED
                || type == PacketType.Play.Client.HELD_ITEM_CHANGE
                || type == PacketType.Play.Client.ANIMATION
                || type == PacketType.Play.Client.USE_ITEM
                || type == PacketType.Play.Client.INTERACT_ENTITY) {
            onActivity();
        }
    }

    /** One "the client is in use" event (chat, hotbar, swing, ...). Public for tests and replays. */
    public void onActivity() {
        if (activity < Integer.MAX_VALUE) {
            activity++;
        }
    }

    private boolean canWalk() {
        if (player.attributes().value(AttributeState.MOVEMENT_SPEED) < MIN_WALK_SPEED) {
            return false;
        }
        return player.effects().level(TrackedEffect.SLOWNESS) < STANDSTILL_SLOWNESS_LEVEL;
    }

    private void tryBait(String reason) {
        FreecamBaitCheck target = baitCheck();
        if (target == null) {
            baitedThisPhase = true;
            return;
        }
        if (target.active()) {
            baitedThisPhase = true;
            return;
        }
        if (target.arm(reason)) {
            baitedThisPhase = true;
        } else {
            nextBaitAttempt = frozenTicks + RETRY_TICKS;
        }
    }

    private FreecamBaitCheck baitCheck() {
        if (!baitResolved) {
            baitResolved = true;
            try {
                baitCheck = player.checks().get(FreecamBaitCheck.class);
            } catch (RuntimeException notRegistered) {
                baitCheck = null;
            }
        }
        return baitCheck;
    }

    private void resetPhase() {
        frozenTicks = 0;
        activity = 0;
        baitedThisPhase = false;
        nextBaitAttempt = 0;
    }

    /** Client ticks the head rotation and body have been frozen (tests, diagnostics). */
    public int frozenTicks() {
        return frozenTicks;
    }

    /** Activity events counted in the current frozen phase (tests, diagnostics). */
    public int activity() {
        return activity;
    }
}
