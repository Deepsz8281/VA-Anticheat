package dev.vaplus.anticheat.check.impl.movement;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.TrackedEffect;
import dev.vaplus.anticheat.simulation.SimulationResult;

import java.util.List;

/**
 * NoSlow: moving at full speed while the server knows the player is using an item (eating,
 * drinking, drawing a bow, blocking, ...).
 *
 * <p><b>Proof of item use.</b> The server never has to guess the held item: vanilla synchronises the
 * "hand active" bit (bit 0 of the living-entity flags, entity-data index 8) of the player's own
 * entity to the client, and the local player's slowdown ({@code input * 0.2}) is driven by exactly
 * that flag. The check therefore tracks that bit from the outbound ENTITY_METADATA of the player's
 * own entity. The flag only counts as <em>confirmed</em> once the client acknowledged a marker sent
 * after the packet; it is dropped at once when the server clears it, when the client sends
 * RELEASE_USE_ITEM or changes its held slot. Unknown, unconfirmed or stale state means "do not judge".
 *
 * <p><b>Verdict.</b> While confirmed, a COMPLETE single-tick simulation on the ground is judged
 * after {@code grace-ticks}: the engine enumerates both the slowed and the unslowed input
 * candidates, so the check only reads {@link SimulationResult#candidateIndex()}. A packet counts when
 * the winning candidate has movement input, <em>no</em> item-use slowdown, no server velocity and
 * no jump, fits the reported movement ({@code threshold} plus uncertainty) and the player really
 * moved at least {@code min-speed} blocks. A judged packet that is explained by the slowed (or by
 * no) input pays the buffer back. Skipped simulations (unknown or special blocks, liquids, pending
 * attribute/effect/world changes, vehicles, flight, gliding) are never judged.
 *
 * <p><b>Speed bound (air, jumps, bunny hops).</b> The candidate rule above only judges plain ground
 * ticks, so a NoSlow that jumps or hops while eating would never be judged. Every simulated
 * single-tick packet while the use is confirmed (ground or air) is therefore also checked against an
 * upper bound that needs no candidate: with the slowed input (at most {@code 0.2 × 0.98 × √2}) the
 * horizontal speed of a tick is at most
 * {@code previous × friction + acceleration(friction)} over every vanilla friction (air 0.91, default
 * 0.6, slime 0.8, ice 0.98, blue ice 0.989; ground acceleration {@code speed × 0.216 / f³}), with the
 * movement-speed attribute, Speed levels and the sprint multiplier all counted generously, plus the
 * 0.2 sprint-jump boost on a jump tick while the client claims to sprint. The client's ground flag is
 * not trusted (the maximum covers both). The excess above {@code bound-tolerance} is summed with 5%
 * decay per tick; {@code bound-threshold} is one violation. Collisions only remove speed.
 *
 * <p>Sprinting while using an item is covered by the same rule: the engine only has an unslowed
 * candidate for it. UNCONFIRMED: the vanilla index/bit of the flag on every supported version
 * (verified by reading, not by capture) and that the own-entity metadata is always sent to the
 * player; if it is not, the check simply never judges. Tuning values are estimates.
 */
public final class NoSlowCheck extends Check implements PositionCheck, PacketCheck, OutboundPacketCheck {

    /** Entity-data index of the living-entity flags byte (UNCONFIRMED on 26.x). */
    public static final int LIVING_FLAGS_INDEX = 8;
    /** Bit 0 of the living-entity flags: a hand is active (using an item). */
    public static final int USING_ITEM_BIT = 0x01;

    /** TUNING: client ticks after the confirmed start before movement is judged (momentum fades). */
    public static final int DEFAULT_GRACE_TICKS = 8;
    /** TUNING: horizontal blocks per tick; above the slowed maximum (about 0.06 with Speed II). */
    public static final double DEFAULT_MIN_SPEED = 0.12;
    /** TUNING: residual (blocks) the unslowed candidate may have; plus engine uncertainty. */
    public static final double DEFAULT_THRESHOLD = 0.02;
    /** TUNING: blocks per tick above the slowed speed bound that are ignored (entity pushing, rounding). */
    public static final double DEFAULT_BOUND_TOLERANCE = 0.008;
    /** TUNING: summed excess (blocks) that is one violation; NoSlow hops add about 0.015 per tick. */
    public static final double DEFAULT_BOUND_THRESHOLD = 0.1;
    /** Largest slowed input vector: 0.98 per key, × 0.2 for the item use, diagonal. */
    static final double SLOWED_INPUT = 0.98 * 0.2 * Math.sqrt(2.0);
    private static final double[] FRICTIONS = {0.6, 0.8, 0.98, 0.989};
    private static final double BOUND_DECAY = 0.95;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("noslow", CheckCategory.MOVEMENT)
            .displayName("NoSlow")
            .description("Full movement speed while using an item")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(4.0)
                    .withBufferDecay(0.5)
                    .withBufferMax(10.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE, ExemptionCause.VEHICLE, ExemptionCause.KNOCKBACK,
                    ExemptionCause.EXPLOSION, ExemptionCause.PORTAL, ExemptionCause.ELYTRA_BOOST,
                    ExemptionCause.WIND_CHARGE, ExemptionCause.RIPTIDE, ExemptionCause.BOUNCE,
                    ExemptionCause.LUNGE)
            .build();

    private int graceTicks = DEFAULT_GRACE_TICKS;
    private double minSpeed = DEFAULT_MIN_SPEED;
    private double threshold = DEFAULT_THRESHOLD;
    private boolean checkBound = true;
    private double boundTolerance = DEFAULT_BOUND_TOLERANCE;
    private double boundThreshold = DEFAULT_BOUND_THRESHOLD;

    private boolean previousKnown;
    private double previousMoved;
    private double previousDy;
    private double boundScore;

    /** Generation counter: invalidates acknowledgement tasks of superseded flag changes. */
    private int epoch;
    private boolean confirmed;
    private int usingTicks;

    public NoSlowCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        graceTicks = Math.max(1, Math.min(200, options.getInt("grace-ticks", DEFAULT_GRACE_TICKS)));
        double speed = options.getDouble("min-speed", DEFAULT_MIN_SPEED);
        minSpeed = Double.isFinite(speed) && speed >= 0.05 && speed <= 2.0 ? speed : DEFAULT_MIN_SPEED;
        double tolerance = options.getDouble("threshold", DEFAULT_THRESHOLD);
        threshold = Double.isFinite(tolerance) && tolerance >= 0.0 && tolerance <= 1.0 ? tolerance : DEFAULT_THRESHOLD;
        checkBound = options.getBoolean("check-bound", true);
        double slack = options.getDouble("bound-tolerance", DEFAULT_BOUND_TOLERANCE);
        boundTolerance = Double.isFinite(slack) && slack >= 0.0 && slack <= 0.5 ? slack : DEFAULT_BOUND_TOLERANCE;
        double limit = options.getDouble("bound-threshold", DEFAULT_BOUND_THRESHOLD);
        boundThreshold = Double.isFinite(limit) && limit > 0.0 && limit <= 5.0 ? limit : DEFAULT_BOUND_THRESHOLD;
    }

    @Override
    protected void onReset() {
        stop();
    }

    // --- state tracking ------------------------------------------------------------------------

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.ENTITY_METADATA) {
            if (event.getUser() == null) {
                return;
            }
            int own = event.getUser().getEntityId();
            WrapperPlayServerEntityMetadata packet = new WrapperPlayServerEntityMetadata(event);
            if (own <= 0 || packet.getEntityId() != own) {
                return;
            }
            for (EntityData<?> data : packet.getEntityMetadata()) {
                if (data.getIndex() == LIVING_FLAGS_INDEX && data.getValue() instanceof Number value) {
                    onUsingFlag((value.intValue() & USING_ITEM_BIT) != 0, event.getTasksAfterSend());
                }
            }
        } else if (event.getPacketType() == PacketType.Play.Server.RESPAWN
                || event.getPacketType() == PacketType.Play.Server.JOIN_GAME) {
            stop();
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!confirmed) {
            return;
        }
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            stop();
        } else if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING
                && new WrapperPlayClientPlayerDigging(event).getAction() == DiggingAction.RELEASE_USE_ITEM) {
            stop();
        }
    }

    /**
     * Server told the client whether a hand is active. Clearing is immediate (the client may still be
     * slowed for a moment, which only means "not judged"); setting is confirmed after the client
     * acknowledged a marker sent behind the packet.
     */
    void onUsingFlag(boolean using, List<Runnable> tasksAfterSend) {
        if (!using) {
            stop();
            return;
        }
        int generation = ++epoch;
        player.acks().bracket(tasksAfterSend, null, () -> {
            if (generation == epoch) {
                confirmed = true;
                usingTicks = 0;
            }
        });
    }

    private void stop() {
        epoch++;
        confirmed = false;
        usingTicks = 0;
        boundScore = 0.0;
    }

    // --- judging -------------------------------------------------------------------------------

    @Override
    public void onPosition(MovementUpdate update) {
        boolean hadPrevious = previousKnown;
        double lastMoved = previousMoved;
        double lastDy = previousDy;
        previousKnown = update.elapsedTicks() <= 1 && !update.teleport() && !update.firstPosition();
        previousMoved = update.horizontalDistance();
        previousDy = update.deltaY();
        if (!confirmed) {
            return;
        }
        usingTicks += Math.max(1, update.elapsedTicks());
        SimulationResult result = update.simulation();
        if (checkBound && hadPrevious && usingTicks > graceTicks && boundJudgeable(update, result)) {
            judgeBound(update.horizontalDistance(), lastMoved, update.deltaY(), lastDy);
        }
        if (!result.complete() || result.ticksSimulated() != 1 || usingTicks <= graceTicks || isExempt()
                || update.teleport() || update.firstPosition()
                || !update.fromGround() || !result.predictedOnGround()
                || player.pose().gliding() || player.pose().swimming() || player.vehicle().inVehicle()
                || player.abilities().flying()) {
            return;
        }
        // Candidate encoding: see PredictionSimulator#candidateIndex.
        int index = result.candidateIndex();
        int rest = index / 9;
        int forward = (index % 9) / 3 - 1;
        int strafe = index % 3 - 1;
        int itemUse = rest & 1;
        int jump = (rest >> 2) & 1;
        int velocities = rest >> 3;
        if (velocities != 0 || jump != 0) {
            return;
        }
        double limit = threshold + result.uncertainty();
        if (result.horizontalOffset() > limit) {
            return;
        }
        if (itemUse == 1 || (forward == 0 && strafe == 0)) {
            lowerBuffer();
            return;
        }
        double moved = update.horizontalDistance();
        if (moved < minSpeed) {
            return;
        }
        if (debugging()) {
            debug("full speed while using: moved=" + MovementOptions.number(moved) + " buffer="
                    + MovementOptions.number(buffer()));
        }
        if (raiseBuffer(1.0)) {
            violation("moved=" + MovementOptions.number(moved)
                    + " using-ticks=" + usingTicks
                    + " offset=" + MovementOptions.number(result.horizontalOffset())
                    + " uncertainty=" + MovementOptions.number(result.uncertainty()));
        }
    }

    private boolean boundJudgeable(MovementUpdate update, SimulationResult result) {
        if (!result.complete() || result.ticksSimulated() != 1 || update.elapsedTicks() > 1 || isExempt()
                || update.teleport() || update.firstPosition()
                || player.pose().gliding() || player.pose().swimming() || player.vehicle().inVehicle()
                || player.abilities().flying()) {
            return false;
        }
        // No server velocity in the winning candidate (knockback, explosions are exempt anyway).
        return result.candidateIndex() / 9 >> 3 == 0;
    }

    /**
     * Decision logic on primitives (tests): horizontal distance of this and of the previous tick and
     * the vertical motion of both, while the item use is confirmed.
     */
    void judgeBound(double moved, double previous, double dy, double previousDy) {
        double bound = speedBound(previous);
        boolean jumped = dy > 0.2 && previousDy <= 0.0;
        if (jumped && (player.pose().sprinting() || player.pose().sprintKey())) {
            bound += dev.vaplus.anticheat.simulation.PhysicsConstants.SPRINT_JUMP_BOOST;
        }
        double excess = moved - bound - boundTolerance;
        boundScore = Math.max(0.0, boundScore * BOUND_DECAY + excess);
        if (boundScore <= boundThreshold) {
            return;
        }
        if (debugging()) {
            debug("over slowed bound: moved=" + MovementOptions.number(moved) + " bound="
                    + MovementOptions.number(bound) + " score=" + MovementOptions.number(boundScore));
        }
        boundScore = 0.0;
        violation("bound moved=" + MovementOptions.number(moved)
                + " limit=" + MovementOptions.number(bound)
                + " using-ticks=" + usingTicks
                + (jumped ? " jump" : ""));
    }

    /** Largest horizontal distance a slowed player can cover this tick after {@code previous}. */
    double speedBound(double previous) {
        double speed = Math.max(player.attributes().value(AttributeState.MOVEMENT_SPEED), 0.0)
                * (1.0 + 0.2 * player.effects().level(TrackedEffect.SPEED))
                * dev.vaplus.anticheat.simulation.PhysicsConstants.SPRINT_MULTIPLIER;
        double bound = previous * dev.vaplus.anticheat.simulation.PhysicsConstants.HORIZONTAL_DRAG
                + dev.vaplus.anticheat.simulation.PhysicsConstants.AIR_ACCELERATION
                * dev.vaplus.anticheat.simulation.PhysicsConstants.SPRINT_MULTIPLIER * SLOWED_INPUT;
        for (double friction : FRICTIONS) {
            double ground = previous * friction * dev.vaplus.anticheat.simulation.PhysicsConstants.HORIZONTAL_DRAG
                    + speed * (dev.vaplus.anticheat.simulation.PhysicsConstants.GROUND_ACCEL_NUMERATOR
                    / (friction * friction * friction)) * SLOWED_INPUT;
            bound = Math.max(bound, ground);
        }
        return bound;
    }

    /** Summed excess over the slowed speed bound (tests, diagnostics). */
    public double boundScore() {
        return boundScore;
    }

    /** Whether the item-use flag is currently confirmed (tests, diagnostics). */
    public boolean usingConfirmed() {
        return confirmed;
    }
}
