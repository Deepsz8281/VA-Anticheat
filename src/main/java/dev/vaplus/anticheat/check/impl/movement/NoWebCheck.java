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
import dev.vaplus.anticheat.world.mirror.WorldMirror;

/**
 * NoWeb: moving through cobwebs or sweet berry bushes faster than the vanilla "stuck" slowdown allows.
 *
 * <p>Vanilla ({@code Entity.makeStuckInBlock} / {@code Entity.move}): when the player's box touched a
 * cobweb or a berry bush at the end of the previous tick, the next movement is multiplied by a stuck
 * factor and the stored motion is reset to zero afterwards. So there is no momentum: one tick moves at
 * most {@code (input acceleration + sprint-jump boost) x factor} horizontally. Input acceleration on
 * the ground is the movement speed (sprinting x1.3; the friction factor is at most 1 on any vanilla
 * block), the sprint-jump boost is 0.2. Factors: cobweb 0.25 (0.5 with the Weaving effect, which is
 * not tracked, so 0.5 is used), sweet berry bush 0.8.
 *
 * <p>Judged only when the box at the start of the move touches such a block, every block around the
 * box is known, no liquid is touched, and the player is not flying, gliding, riding, swimming or
 * within {@link #VELOCITY_GRACE_TICKS} of a server velocity. Uses the same movement-speed attribute as
 * the Speed check (sprint modifier replaced by the x1.3 multiplier).
 */
public final class NoWebCheck extends Check implements PositionCheck {

    static final double COBWEB_FACTOR = 0.5;
    static final double BERRY_FACTOR = 0.8;
    static final double SPRINT_JUMP_BOOST = 0.2;
    static final int VELOCITY_GRACE_TICKS = 20;
    public static final double DEFAULT_MARGIN = 1.1;
    public static final double DEFAULT_TOLERANCE = 0.03;
    private static final double HALF_WIDTH = 0.3;
    private static final double HEIGHT = 1.8;
    private static final double SHRINK = 1.0e-5;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("noweb", CheckCategory.MOVEMENT)
            .displayName("NoWeb")
            .description("Moving through cobwebs or berry bushes without the vanilla slowdown")
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(8.0)
                    .withSetbackVl(-1.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE, ExemptionCause.VEHICLE, ExemptionCause.RIPTIDE,
                    ExemptionCause.WIND_CHARGE, ExemptionCause.ELYTRA_BOOST, ExemptionCause.LUNGE)
            .build();

    private final ComponentKey<WorldMirror> worldKey;
    private final ComponentKey<VelocityState> velocityKey;

    private double margin = DEFAULT_MARGIN;
    private double tolerance = DEFAULT_TOLERANCE;
    private boolean checkBerries = true;

    private long seenVelocities;
    private long velocityTick = Long.MIN_VALUE / 2;

    public NoWebCheck(PlayerData player, ComponentKey<WorldMirror> worldKey, ComponentKey<VelocityState> velocityKey) {
        super(player, DESCRIPTOR);
        this.worldKey = worldKey;
        this.velocityKey = velocityKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        margin = Math.max(1.0, options.getDouble("margin", DEFAULT_MARGIN));
        tolerance = Math.max(0.0, options.getDouble("tolerance", DEFAULT_TOLERANCE));
        checkBerries = options.getBoolean("check-berries", true);
    }

    @Override
    public void onPosition(MovementUpdate update) {
        long tick = player.clientTicks();
        VelocityState velocity = player.component(velocityKey);
        if (velocity.size() > 0 || velocity.registered() != seenVelocities) {
            seenVelocities = velocity.registered();
            velocityTick = tick;
        }
        if (!update.positionChanged() || update.firstPosition() || update.teleport() || update.elapsedTicks() != 1
                || tick - velocityTick <= VELOCITY_GRACE_TICKS || !judgeable()) {
            return;
        }
        double factor = stuckFactor(update.fromX(), update.fromY(), update.fromZ());
        if (Double.isNaN(factor)) {
            return;
        }
        double speed = player.attributes().valueWithout(AttributeState.MOVEMENT_SPEED, SpeedCheck.SPRINT_MODIFIER)
                * SpeedCheck.SPRINT_MULTIPLIER;
        boolean jumped = update.fromGround() && update.deltaY() > 0.0;
        double limit = (speed + (jumped ? SPRINT_JUMP_BOOST : 0.0)) * factor * margin + tolerance;
        double moved = update.horizontalDistance();
        if (moved <= limit) {
            lowerBuffer(0.05);
            return;
        }
        String details = (factor == COBWEB_FACTOR ? "cobweb" : "berry-bush") + " moved="
                + MovementOptions.number(moved) + " max=" + MovementOptions.number(limit)
                + (jumped ? " jump" : "");
        if (debugging()) {
            debug(details + " buffer=" + MovementOptions.number(buffer()));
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
        if (player.abilities().flying() || player.abilities().flightAllowed() || pose.gliding()
                || pose.glideRequested() || pose.swimming() || pose.riptiding()) {
            return false;
        }
        return !player.attributes().pending() && !player.effects().anyPending();
    }

    /**
     * Stuck factor of the box at the given feet position: the most lenient factor among the touched
     * slowing blocks, {@code NaN} when none is touched, a block is unknown or a liquid is touched.
     */
    double stuckFactor(double x, double y, double z) {
        WorldMirror world = player.component(worldKey);
        if (world.pending().any()) {
            return Double.NaN;
        }
        int minX = (int) Math.floor(x - HALF_WIDTH + SHRINK);
        int maxX = (int) Math.floor(x + HALF_WIDTH - SHRINK);
        int minY = (int) Math.floor(y + SHRINK);
        int maxY = (int) Math.floor(y + HEIGHT - SHRINK);
        int minZ = (int) Math.floor(z - HALF_WIDTH + SHRINK);
        int maxZ = (int) Math.floor(z + HALF_WIDTH - SHRINK);
        double factor = Double.NaN;
        for (int bx = minX; bx <= maxX; bx++) {
            for (int by = minY; by <= maxY; by++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    BlockSnapshot block = world.getBlock(bx, by, bz);
                    if (!block.known() || block.properties().liquid() != BlockProperties.Liquid.NONE) {
                        return Double.NaN;
                    }
                    String key = block.key().value();
                    double here = "minecraft:cobweb".equals(key) ? COBWEB_FACTOR
                            : checkBerries && "minecraft:sweet_berry_bush".equals(key) ? BERRY_FACTOR : Double.NaN;
                    if (!Double.isNaN(here) && (Double.isNaN(factor) || here > factor)) {
                        factor = here;
                    }
                }
            }
        }
        return factor;
    }
}
