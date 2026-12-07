package dev.vaplus.anticheat.check.impl.movement;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.player.state.PoseState;
import dev.vaplus.anticheat.world.mirror.BlockProperties;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

/**
 * SafeWalk / Eagle (1.21.2+ clients, which report their movement keys in the input packet).
 *
 * <ul>
 *   <li>{@code safewalk}: standing still on the ground at a block edge for {@code min-ticks} ticks
 *       while movement keys push over the edge, without sneaking and without a wall. Vanilla only
 *       stops a player at an edge while the sneak key is down ({@code Player.maybeBackOffFromEdge});
 *       without it the player walks off. SafeWalk modules apply the edge clamp without the key.</li>
 *   <li>{@code eagle}: automatic sneak taps at the last possible moment. For every short sneak tap
 *       (at most {@code max-tap-ticks}) the remaining support in the walking direction just before the
 *       tap is recorded; {@code eagle-samples} taps in a row that all left at most
 *       {@code eagle-margin} blocks of support are flagged. Humans who bridge this way press sneak
 *       at varying distances from the edge. Experimental, a pattern and not a proof.</li>
 * </ul>
 * Edge test: the player's 0.6 wide footprint is moved along the input direction in small steps until
 * no block below it has collision; unknown blocks skip the tick. Not judged while flying, gliding,
 * swimming, riding, during exemptions, or with a movement speed attribute too low to move.
 */
public final class SafeWalkCheck extends Check implements ClientTickCheck {

    public static final int DEFAULT_MIN_TICKS = 5;
    public static final double DEFAULT_EDGE_DISTANCE = 0.1;
    public static final double DEFAULT_STILL = 0.005;
    public static final int DEFAULT_MAX_TAP_TICKS = 3;
    public static final int DEFAULT_EAGLE_SAMPLES = 12;
    public static final double DEFAULT_EAGLE_MARGIN = 0.1;
    /** Furthest distance the edge search looks ahead. */
    static final double SEARCH_DISTANCE = 0.6;
    static final double SEARCH_STEP = 0.025;
    /** Speed per tick below which the player is not bridging (eagle samples need motion). */
    static final double EAGLE_MIN_SPEED = 0.04;
    private static final double HALF_WIDTH = 0.3;
    private static final double SHRINK = 1.0e-5;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("safewalk", CheckCategory.MOVEMENT)
            .displayName("SafeWalk")
            .description("Stopping at block edges without sneaking, or perfectly timed sneak taps (eagle)")
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(6.0)
                    .withSetbackVl(-1.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE, ExemptionCause.VEHICLE)
            .build();

    private final ComponentKey<WorldMirror> worldKey;

    private boolean checkSafeWalk = true;
    private int minTicks = DEFAULT_MIN_TICKS;
    private double edgeDistance = DEFAULT_EDGE_DISTANCE;
    private double still = DEFAULT_STILL;
    private boolean checkEagle = true;
    private int maxTapTicks = DEFAULT_MAX_TAP_TICKS;
    private int eagleSamples = DEFAULT_EAGLE_SAMPLES;
    private double eagleMargin = DEFAULT_EAGLE_MARGIN;

    private boolean previousKnown;
    private double previousX;
    private double previousZ;
    private int stillStreak;

    // eagle
    private boolean shiftDown;
    private int tapTicks;
    private double tapMargin = Double.NaN;
    private double lastMargin = Double.NaN;
    private double lastSpeed;
    private int closeTaps;

    public SafeWalkCheck(PlayerData player, ComponentKey<WorldMirror> worldKey) {
        super(player, DESCRIPTOR);
        this.worldKey = worldKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        checkSafeWalk = options.getBoolean("check-safewalk", true);
        int ticks = options.getInt("min-ticks", DEFAULT_MIN_TICKS);
        minTicks = ticks >= 2 && ticks <= 100 ? ticks : DEFAULT_MIN_TICKS;
        edgeDistance = clamp(options.getDouble("edge-distance", DEFAULT_EDGE_DISTANCE), 0.025, 0.5);
        still = clamp(options.getDouble("still-distance", DEFAULT_STILL), 0.0, 0.05);
        checkEagle = options.getBoolean("check-eagle", true);
        int tap = options.getInt("max-tap-ticks", DEFAULT_MAX_TAP_TICKS);
        maxTapTicks = tap >= 1 && tap <= 20 ? tap : DEFAULT_MAX_TAP_TICKS;
        int samples = options.getInt("eagle-samples", DEFAULT_EAGLE_SAMPLES);
        eagleSamples = samples >= 4 && samples <= 100 ? samples : DEFAULT_EAGLE_SAMPLES;
        eagleMargin = clamp(options.getDouble("eagle-margin", DEFAULT_EAGLE_MARGIN), 0.0, 0.5);
    }

    private static double clamp(double value, double min, double max) {
        return Double.isFinite(value) ? Math.max(min, Math.min(max, value)) : min;
    }

    @Override
    protected void onReset() {
        previousKnown = false;
        stillStreak = 0;
        shiftDown = false;
        tapTicks = 0;
        closeTaps = 0;
        lastMargin = Double.NaN;
    }

    @Override
    public void onClientTick() {
        MovementState movement = player.movement();
        PoseState pose = player.pose();
        if (!movement.positionKnown()) {
            previousKnown = false;
            return;
        }
        double x = movement.x();
        double z = movement.z();
        double moved = previousKnown ? Math.hypot(x - previousX, z - previousZ) : Double.NaN;
        previousX = x;
        previousZ = z;
        previousKnown = true;
        if (!player.tickEndMode() || !pose.inputKnown() || !judgeable(pose)) {
            stillStreak = 0;
            closeTaps = 0;
            shiftDown = pose.shift();
            lastMargin = Double.NaN;
            return;
        }
        double margin = edgeMargin(pose);
        onTick(pose.shift(), movement.onGround(), movement.horizontalCollision(),
                pose.forwardImpulse() != 0 || pose.strafeImpulse() != 0, moved, margin);
    }

    /**
     * Primitive entry point (tests): one client tick.
     *
     * @param margin remaining support along the input direction ({@code +inf} beyond the search
     *               distance, {@code NaN} unknown or no input)
     */
    void onTick(boolean shift, boolean onGround, boolean collision, boolean input, double moved, double margin) {
        safeWalk(shift, onGround, collision, input, moved, margin);
        eagle(shift, onGround, moved, margin);
    }

    private void safeWalk(boolean shift, boolean onGround, boolean collision, boolean input, double moved, double margin) {
        if (!checkSafeWalk || shift || !onGround || collision || !input || Double.isNaN(moved) || Double.isNaN(margin)
                || moved > still || margin > edgeDistance) {
            stillStreak = 0;
            return;
        }
        if (++stillStreak < minTicks) {
            return;
        }
        String details = "safewalk held at an edge for " + stillStreak + " ticks without sneaking (support "
                + MovementOptions.number(margin) + ")";
        stillStreak = 0;
        flag(details);
    }

    private void eagle(boolean shift, boolean onGround, double moved, double margin) {
        if (!checkEagle) {
            return;
        }
        if (shift && !shiftDown) {
            tapTicks = 0;
            // the decision was made with the position of the tick before the press
            tapMargin = onGround && lastSpeed >= EAGLE_MIN_SPEED ? lastMargin : Double.NaN;
        }
        if (shift) {
            tapTicks++;
        } else if (shiftDown) {
            recordTap(tapTicks <= maxTapTicks ? tapMargin : Double.NaN);
        }
        shiftDown = shift;
        if (!shift) {
            lastMargin = margin;
            lastSpeed = Double.isNaN(moved) ? 0.0 : moved;
        }
    }

    private void recordTap(double margin) {
        if (Double.isNaN(margin)) {
            // a long sneak or a tap without bridging: not part of an eagle pattern
            closeTaps = 0;
            return;
        }
        if (margin > eagleMargin) {
            closeTaps = 0;
            lowerBuffer();
            return;
        }
        if (++closeTaps >= eagleSamples) {
            closeTaps = 0;
            flag("eagle " + eagleSamples + " sneak taps in a row with at most "
                    + MovementOptions.number(eagleMargin) + " blocks of support left");
        }
    }

    private boolean judgeable(PoseState pose) {
        if (isExempt() || player.vehicle().inVehicle() || player.abilities().flying() || pose.gliding()
                || pose.swimming() || pose.riptiding()) {
            return false;
        }
        return player.attributes().movementSpeed() >= 0.03 && !player.attributes().pending();
    }

    /** Remaining support along the input direction, see {@link #onTick}. */
    private double edgeMargin(PoseState pose) {
        int forward = pose.forwardImpulse();
        int strafe = pose.strafeImpulse();
        if (forward == 0 && strafe == 0) {
            return Double.NaN;
        }
        MovementState movement = player.movement();
        double yaw = Math.toRadians(movement.yaw());
        double sin = Math.sin(yaw);
        double cos = Math.cos(yaw);
        // vanilla getInputVector: (xxa, zza) rotated by the yaw
        double dx = strafe * cos - forward * sin;
        double dz = forward * cos + strafe * sin;
        double length = Math.hypot(dx, dz);
        return supportMargin(movement.x(), movement.y(), movement.z(), dx / length, dz / length);
    }

    /**
     * Distance along (dirX, dirZ) after which no block under the footprint has collision;
     * {@code +inf} if support lasts beyond {@link #SEARCH_DISTANCE}, {@code NaN} if a block is unknown
     * or the player is not supported at all.
     */
    double supportMargin(double x, double y, double z, double dirX, double dirZ) {
        WorldMirror world = player.component(worldKey);
        if (world.pending().any()) {
            return Double.NaN;
        }
        int below = (int) Math.floor(y - 1.0e-3);
        for (double offset = 0.0; offset <= SEARCH_DISTANCE + 1.0e-9; offset += SEARCH_STEP) {
            int support = supported(world, x + dirX * offset, below, z + dirZ * offset);
            if (support < 0) {
                return Double.NaN;
            }
            if (support == 0) {
                return offset == 0.0 ? Double.NaN : offset;
            }
        }
        return Double.POSITIVE_INFINITY;
    }

    /** 1 = some block under the footprint has collision, 0 = none, -1 = unknown. */
    private static int supported(WorldMirror world, double x, int y, double z) {
        int minX = (int) Math.floor(x - HALF_WIDTH + SHRINK);
        int maxX = (int) Math.floor(x + HALF_WIDTH - SHRINK);
        int minZ = (int) Math.floor(z - HALF_WIDTH + SHRINK);
        int maxZ = (int) Math.floor(z + HALF_WIDTH - SHRINK);
        boolean unknown = false;
        for (int bx = minX; bx <= maxX; bx++) {
            for (int bz = minZ; bz <= maxZ; bz++) {
                BlockSnapshot block = world.getBlock(bx, y, bz);
                if (!block.known()) {
                    unknown = true;
                } else if (block.properties().collision() != BlockProperties.Collision.EMPTY) {
                    return 1;
                }
            }
        }
        return unknown ? -1 : 0;
    }

    private void flag(String details) {
        if (debugging()) {
            debug(details + " buffer=" + MovementOptions.number(buffer()));
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }
}
