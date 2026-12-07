package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.check.impl.world.FreecamCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;

import java.util.Locale;

/**
 * InteractReach: right-clicking an entity (mounting boats, minecarts and horses, trading, leashing,
 * placing items into item frames, posing armor stands, using items on mobs) from beyond the entity
 * interaction range. The {@code reach} check judges attacks only; placing boats, armor stands and end
 * crystals on blocks is judged by the {@code scaffold} check's {@code reach} signal, which covers every
 * placement packet whatever the held item.
 *
 * <p>The vanilla client sends {@code INTERACT_AT} and/or {@code INTERACT} only for the entity its pick
 * ray hit within the {@code entity_interaction_range} attribute (3.0; at least 6 in creative). The
 * distance judged is the smallest distance between the target's current hitbox (grown by
 * {@code hitbox-tolerance}) and every eye the player may have used: the previous and current
 * positions, from the crawling to the standing eye height scaled by the {@code scale} attribute.
 * Interactions are not lag compensated. Instead the limit grows by how far the entity can have moved
 * since the client saw it: its last per-update step times the round trip in ticks plus
 * {@link #INTERPOLATION_TICKS} (a fast ice boat may be several blocks away from where the client
 * clicked it). {@code tolerance} covers the rest; a vehicle-reach module that mounts a standing boat
 * from 5-6 blocks is still far beyond it.
 * At most one judgement per client tick and entity (vanilla sends both actions for one click).
 */
public final class InteractReachCheck extends Check implements PacketCheck {

    public static final double DEFAULT_TOLERANCE = 1.0;
    public static final double DEFAULT_HITBOX_TOLERANCE = 0.1;
    static final double CRAWL_EYE_HEIGHT = 0.4;
    /** Remote entities interpolate over 3 ticks, plus one tick of phase. */
    static final int INTERPOLATION_TICKS = 4;
    /** Round trips above this (in ticks) are not judged at all: the entity could be anywhere. */
    static final int MAX_LAG_TICKS = 20;
    private static final int EYE_STEPS = 4;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("interactreach", CheckCategory.COMBAT)
            .displayName("InteractReach")
            .description("Right-clicking entities (vehicles, villagers, armor stands) beyond the interaction range")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(6.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.VEHICLE, ExemptionCause.GAMEMODE_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE)
            .build();

    private final ComponentKey<NearbyPlayers> trackedKey;

    private double tolerance = DEFAULT_TOLERANCE;
    private double hitboxTolerance = DEFAULT_HITBOX_TOLERANCE;

    private long judgedTick = Long.MIN_VALUE;
    private int judgedEntity;

    public InteractReachCheck(PlayerData player, ComponentKey<NearbyPlayers> trackedKey) {
        super(player, DESCRIPTOR);
        this.trackedKey = trackedKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        double t = options.getDouble("tolerance", DEFAULT_TOLERANCE);
        tolerance = Double.isFinite(t) && t >= 0.0 && t <= 5.0 ? t : DEFAULT_TOLERANCE;
        double h = options.getDouble("hitbox-tolerance", DEFAULT_HITBOX_TOLERANCE);
        hitboxTolerance = Double.isFinite(h) && h >= 0.0 && h <= 1.0 ? h : DEFAULT_HITBOX_TOLERANCE;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.INTERACT_ENTITY) {
            return;
        }
        WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
        if (packet.getAction() != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
            onInteract(packet.getEntityId());
        }
    }

    /** Primitive entry point (tests): a right-click on an entity. */
    void onInteract(int entityId) {
        long tick = player.clientTicks();
        if (tick == judgedTick && entityId == judgedEntity) {
            return;
        }
        judgedTick = tick;
        judgedEntity = entityId;
        MovementState movement = player.movement();
        if (isExempt() || !movement.positionKnown() || player.vehicle().inVehicle() || player.attributes().pending()) {
            return;
        }
        NearbyPlayers tracked = player.component(trackedKey);
        int index = tracked.indexOf(entityId);
        if (index < 0) {
            return;
        }
        double scale = player.attributes().scale();
        double distance = Math.min(closest(movement.x(), movement.y(), movement.z(), scale, tracked, index),
                closest(movement.lastX(), movement.lastY(), movement.lastZ(), scale, tracked, index));
        long rtt = Math.max(player.acks().rttMillis(), player.acks().smoothedRttMillis());
        long lagTicks = rtt < 0 ? MAX_LAG_TICKS : (rtt + 49) / 50;
        if (lagTicks > MAX_LAG_TICKS) {
            return;
        }
        double range = interactionRange();
        double limit = range + tolerance + tracked.lastStep(index) * (lagTicks + INTERPOLATION_TICKS);
        if (distance <= limit) {
            lowerBuffer();
            return;
        }
        String details = String.format(Locale.ROOT, "entity=%d distance=%.3f limit=%.3f (range %.2f)",
                entityId, distance, limit, range);
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }

    private double closest(double x, double y, double z, double scale, NearbyPlayers tracked, int index) {
        double low = CRAWL_EYE_HEIGHT * scale;
        double high = FreecamCheck.STANDING_EYE_HEIGHT * scale;
        double best = Double.MAX_VALUE;
        for (int i = 0; i <= EYE_STEPS; i++) {
            double eyeY = y + low + (high - low) * i / EYE_STEPS;
            best = Math.min(best, ReachCheck.distanceToHitbox(x, eyeY, z, tracked, index, hitboxTolerance));
        }
        return best;
    }

    private double interactionRange() {
        double range = player.attributes().entityInteractionRange();
        if (!(range > 0.0)) {
            range = dev.vaplus.anticheat.player.state.AttributeState.DEFAULT_ENTITY_INTERACTION_RANGE;
        }
        if (player.abilities().gameMode() == com.github.retrooper.packetevents.protocol.player.GameMode.CREATIVE) {
            range = Math.max(range, ReachCheck.CREATIVE_RANGE);
        }
        return range;
    }
}
