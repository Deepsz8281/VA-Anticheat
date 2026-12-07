package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.PoseState;
import dev.vaplus.anticheat.player.state.VelocityState;
import dev.vaplus.anticheat.world.mirror.BlockProperties;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

/**
 * AntiHunger: running at sprint speed on the ground while the server was never told about the sprint.
 *
 * <p>Sprinting costs food only on the server, and only while the server thinks the player sprints
 * ({@code START_SPRINTING}). AntiHunger modules suppress that packet (or send {@code STOP_SPRINTING}
 * right after it) and keep running. On the ground the vanilla terminal speed is about
 * {@code 2.2026 x movement speed} walking and 1.3 times that sprinting, on every vanilla block
 * friction (lower friction lowers the acceleration as much as it raises the momentum). So
 * {@code ground-ticks} ground moves in a row without a jump, faster than the walking terminal speed
 * times {@code margin} plus {@code tolerance}, while the server state says "not sprinting", are
 * flagged. Air moves are skipped (sprint-jump momentum outlasts a stop). The Grim-style {@code nofall}
 * check already covers the on-ground-spoof variant of AntiHunger.
 *
 * <p>Only moves on plain ground count: every block under the hitbox must be known, certain and
 * have the default slipperiness 0.6. On ice a stopped sprint keeps its momentum for many ticks, and
 * soul blocks (Soul Speed) or unknown blocks could raise the speed legitimately.
 *
 * <p>Not judged: flying, gliding, swimming, riding, within
 * {@link #VELOCITY_GRACE_TICKS} of a server velocity, with pending attribute or effect changes, or on
 * clients without tick-end packets. Experimental.
 */
public final class AntiHungerCheck extends Check implements PositionCheck {

    static final double WALK_TERMINAL = 1.0 / (1.0 - 0.6 * 0.91);
    static final int VELOCITY_GRACE_TICKS = 10;
    public static final double DEFAULT_MARGIN = 1.1;
    public static final double DEFAULT_TOLERANCE = 0.02;
    public static final int DEFAULT_GROUND_TICKS = 10;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("antihunger", CheckCategory.MOVEMENT)
            .displayName("AntiHunger")
            .description("Sprinting on the ground without telling the server (no food cost)")
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(8.0)
                    .withSetbackVl(-1.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE, ExemptionCause.VEHICLE, ExemptionCause.RIPTIDE,
                    ExemptionCause.WIND_CHARGE, ExemptionCause.ELYTRA_BOOST, ExemptionCause.LUNGE,
                    ExemptionCause.KNOCKBACK, ExemptionCause.EXPLOSION, ExemptionCause.BOUNCE)
            .build();

    private final ComponentKey<WorldMirror> worldKey;
    private final ComponentKey<VelocityState> velocityKey;

    private double margin = DEFAULT_MARGIN;
    private double tolerance = DEFAULT_TOLERANCE;
    private int groundTicks = DEFAULT_GROUND_TICKS;

    private long seenVelocities;
    private long velocityTick = Long.MIN_VALUE / 2;
    private int run;

    public AntiHungerCheck(PlayerData player, ComponentKey<WorldMirror> worldKey,
                           ComponentKey<VelocityState> velocityKey) {
        super(player, DESCRIPTOR);
        this.worldKey = worldKey;
        this.velocityKey = velocityKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        double m = options.getDouble("margin", DEFAULT_MARGIN);
        margin = Double.isFinite(m) && m >= 1.0 && m <= 1.29 ? m : DEFAULT_MARGIN;
        double t = options.getDouble("tolerance", DEFAULT_TOLERANCE);
        tolerance = Double.isFinite(t) && t >= 0.0 && t <= 0.2 ? t : DEFAULT_TOLERANCE;
        int g = options.getInt("ground-ticks", DEFAULT_GROUND_TICKS);
        groundTicks = g >= 3 && g <= 100 ? g : DEFAULT_GROUND_TICKS;
    }

    @Override
    protected void onReset() {
        run = 0;
    }

    @Override
    public void onPosition(MovementUpdate update) {
        long tick = player.clientTicks();
        VelocityState velocity = player.component(velocityKey);
        if (velocity.size() > 0 || velocity.registered() != seenVelocities) {
            seenVelocities = velocity.registered();
            velocityTick = tick;
        }
        if (update.firstPosition() || update.teleport() || update.elapsedTicks() != 1
                || tick - velocityTick <= VELOCITY_GRACE_TICKS || !judgeable()) {
            run = 0;
            return;
        }
        double walkSpeed = player.attributes().valueWithout(AttributeState.MOVEMENT_SPEED, SpeedCheck.SPRINT_MODIFIER);
        boolean flat = update.fromGround() && update.toGround() && update.deltaY() == 0.0
                && plainGround(update.fromX(), update.fromY(), update.fromZ())
                && plainGround(update.toX(), update.toY(), update.toZ());
        onGroundMove(flat, update.horizontalDistance(), walkSpeed);
    }

    /** Primitive entry point (tests): one judged move, server sprint state already checked. */
    void onGroundMove(boolean flatGround, double moved, double walkSpeed) {
        if (!flatGround) {
            run = 0;
            return;
        }
        double limit = walkSpeed * WALK_TERMINAL * margin + tolerance;
        if (moved <= limit) {
            run = 0;
            lowerBuffer(0.05);
            return;
        }
        if (++run < groundTicks) {
            return;
        }
        run = 0;
        String details = "ground speed " + MovementOptions.number(moved) + " > walking max "
                + MovementOptions.number(limit) + " for " + groundTicks + " ticks without a sprint packet";
        if (debugging()) {
            debug(details + " buffer=" + MovementOptions.number(buffer()));
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }

    /** Every block under the hitbox at (x, y, z) is known, certain and has the default slipperiness. */
    private boolean plainGround(double x, double y, double z) {
        WorldMirror world = player.component(worldKey);
        if (world.pending().any()) {
            return false;
        }
        // vanilla reads friction at y - 0.5 (getBlockPosBelowThatAffectsMyMovement)
        int by = (int) Math.floor(y - 0.5000001);
        for (int bx = (int) Math.floor(x - 0.3); bx <= (int) Math.floor(x + 0.3); bx++) {
            for (int bz = (int) Math.floor(z - 0.3); bz <= (int) Math.floor(z + 0.3); bz++) {
                BlockSnapshot block = world.getBlock(bx, by, bz);
                if (block.uncertain()) {
                    return false;
                }
                BlockProperties properties = block.properties();
                if (properties.collision() != BlockProperties.Collision.EMPTY
                        && (properties.friction() != VanillaBlocks.DEFAULT_FRICTION
                        || properties.speedFactor() != 1.0 || !properties.flags().isEmpty())) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean judgeable() {
        if (isExempt() || !player.tickEndMode() || player.vehicle().inVehicle()) {
            return false;
        }
        PoseState pose = player.pose();
        if (pose.sprinting() || player.abilities().flying() || pose.gliding() || pose.glideRequested()
                || pose.swimming() || pose.riptiding()) {
            return false;
        }
        return !player.attributes().pending() && !player.effects().anyPending();
    }
}
