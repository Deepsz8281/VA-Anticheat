package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.PoseState;
import dev.vaplus.anticheat.player.state.VelocityState;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.Locale;

/**
 * KeepSprint (1.21.2+ clients): no slowdown after a sprint hit on a player.
 *
 * <p>Vanilla ({@code Player.attack}): a charged hit (attack strength above 0.9) while sprinting deals
 * extra knockback and then multiplies the attacker's motion by 0.6 horizontally and stops the sprint.
 * The client runs this for hits on other players (a remote player always reports the hit as landed
 * on the client), before its own movement of that tick. So the movement right after the attack is at
 * most {@code 0.6 x previous movement x friction + input acceleration (+ 0.2 for a sprint jump)}.
 * KeepSprint modules skip the multiplication and keep their full speed.
 *
 * <p>Attack strength is reconstructed like the killaura cooldown-timing signal: ticks since the last
 * swing, slot change or attack against the held item's cooldown {@code 20 / attack_speed}. Judged
 * only for player targets, with known terrain friction, no server velocity within
 * {@link #VELOCITY_GRACE_TICKS}, on foot and out of water.
 */
public final class KeepSprintCheck extends Check implements CombatCheck, PacketCheck, PositionCheck {

    static final double HIT_SLOWDOWN = 0.6;
    static final double CHARGED = 0.9;
    static final double SPRINT_JUMP_BOOST = 0.2;
    static final double AIR_ACCELERATION = 0.026;
    static final double AIR_FRICTION = 0.91;
    static final int VELOCITY_GRACE_TICKS = 20;
    public static final double DEFAULT_TOLERANCE = 0.03;
    /** Below this previous speed the slowdown is too small to see. */
    public static final double DEFAULT_MIN_SPEED = 0.15;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("keepsprint", CheckCategory.COMBAT)
            .displayName("KeepSprint")
            .description("No slowdown after a sprinting hit on a player")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.25)
                    .withBufferMax(8.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE, ExemptionCause.VEHICLE, ExemptionCause.RIPTIDE,
                    ExemptionCause.ELYTRA_BOOST, ExemptionCause.WIND_CHARGE, ExemptionCause.LUNGE)
            .build();

    private final ComponentKey<NearbyPlayers> nearbyKey;
    private final ComponentKey<WorldMirror> worldKey;
    private final ComponentKey<VelocityState> velocityKey;

    private double tolerance = DEFAULT_TOLERANCE;
    private double minSpeed = DEFAULT_MIN_SPEED;

    private long lastResetTick = Long.MIN_VALUE / 2;
    private long hitTick = Long.MIN_VALUE;
    private boolean previousValid;
    private double previousMoved;
    private double previousFriction;
    private long seenVelocities;
    private long velocityTick = Long.MIN_VALUE / 2;

    public KeepSprintCheck(PlayerData player, ComponentKey<NearbyPlayers> nearbyKey,
                           ComponentKey<WorldMirror> worldKey, ComponentKey<VelocityState> velocityKey) {
        super(player, DESCRIPTOR);
        this.nearbyKey = nearbyKey;
        this.worldKey = worldKey;
        this.velocityKey = velocityKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        tolerance = Math.max(0.0, options.getDouble("tolerance", DEFAULT_TOLERANCE));
        minSpeed = Math.max(0.0, options.getDouble("min-speed", DEFAULT_MIN_SPEED));
    }

    @Override
    protected void onReset() {
        previousValid = false;
        hitTick = Long.MIN_VALUE;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.ANIMATION || type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            onCooldownReset();
        }
    }

    /** Primitive entry point (tests): swing or slot change resets the attack cooldown. */
    void onCooldownReset() {
        lastResetTick = player.clientTicks();
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (!attack.attacked()) {
            return;
        }
        NearbyPlayers nearby = player.component(nearbyKey);
        int index = nearby.indexOf(attack.entityId());
        onHit(index >= 0 && nearby.isPlayer(index));
    }

    /** Primitive entry point (tests): an attack; {@code playerTarget} whether a player was hit. */
    void onHit(boolean playerTarget) {
        long tick = player.clientTicks();
        double strength = attackStrength(tick);
        lastResetTick = tick;
        if (playerTarget && player.tickEndMode() && player.pose().sprinting() && strength > CHARGED) {
            hitTick = tick;
        }
    }

    /** Vanilla {@code getAttackStrengthScale(0.5)} from the ticks since the last reset. */
    double attackStrength(long tick) {
        double speed = player.attributes().value(AttributeState.ATTACK_SPEED);
        if (!(speed > 0.0)) {
            return 1.0;
        }
        double delay = 20.0 / speed;
        return Math.min(1.0, Math.max(0.0, ((tick - lastResetTick) + 0.5) / delay));
    }

    @Override
    public void onPosition(MovementUpdate update) {
        long tick = player.clientTicks();
        VelocityState velocity = player.component(velocityKey);
        if (velocity.size() > 0 || velocity.registered() != seenVelocities) {
            seenVelocities = velocity.registered();
            velocityTick = tick;
        }
        if (!update.positionChanged()) {
            return;
        }
        if (update.firstPosition() || update.teleport() || update.elapsedTicks() != 1) {
            previousValid = false;
            hitTick = Long.MIN_VALUE;
            return;
        }
        double moved = update.horizontalDistance();
        boolean judge = hitTick == tick && previousValid && previousMoved >= minSpeed
                && tick - velocityTick > VELOCITY_GRACE_TICKS && judgeable();
        hitTick = Long.MIN_VALUE;
        if (judge) {
            judge(update, moved);
        }
        double friction = update.toGround() ? groundFriction(update.toX(), update.toY(), update.toZ()) : AIR_FRICTION;
        previousValid = !Double.isNaN(friction);
        previousMoved = moved;
        previousFriction = friction;
    }

    private void judge(MovementUpdate update, double moved) {
        double speed = player.attributes().valueWithout(AttributeState.MOVEMENT_SPEED, "minecraft:sprinting") * 1.3;
        double acceleration = update.fromGround() ? speed : AIR_ACCELERATION;
        boolean jumped = update.fromGround() && update.deltaY() > 0.0;
        double limit = HIT_SLOWDOWN * previousMoved * previousFriction + acceleration
                + (jumped ? SPRINT_JUMP_BOOST : 0.0) + tolerance;
        String details = String.format(Locale.ROOT, "moved=%.4f max=%.4f previous=%.4f%s",
                moved, limit, previousMoved, jumped ? " jump" : "");
        if (moved <= limit) {
            lowerBuffer();
            if (debugging()) {
                debug("slowed " + details);
            }
            return;
        }
        if (debugging()) {
            debug("kept " + details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }

    private boolean judgeable() {
        if (isExempt() || player.vehicle().inVehicle()) {
            return false;
        }
        PoseState pose = player.pose();
        return !player.abilities().flying() && !pose.gliding() && !pose.swimming() && !pose.riptiding()
                && !player.attributes().pending() && !player.effects().anyPending();
    }

    /** Ground friction (block slipperiness x 0.91) under the position, NaN when unknown. */
    private double groundFriction(double x, double y, double z) {
        WorldMirror world = player.component(worldKey);
        BlockSnapshot below = world.getBlock((int) Math.floor(x), (int) Math.floor(y - 0.5000001), (int) Math.floor(z));
        return below.known() ? below.properties().friction() * AIR_FRICTION : Double.NaN;
    }
}
