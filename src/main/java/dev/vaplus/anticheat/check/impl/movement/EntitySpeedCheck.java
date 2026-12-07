package dev.vaplus.anticheat.check.impl.movement;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientVehicleMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateAttributes;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.pipeline.AttributeTracker;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * EntitySpeed: a ridden horse-like mount (horse, donkey, mule, skeleton horse, zombie horse) moving
 * faster than its own {@code movement_speed} attribute allows. The client simulates a mount it
 * controls and reports the result in {@code VEHICLE_MOVE}; the attribute arrives from the server in
 * {@code UPDATE_ATTRIBUTES} for the mount's entity id. EXPERIMENTAL.
 *
 * <p>Physics: a ridden horse uses the player ground formula with its attribute as speed, so on normal
 * blocks the terminal ground speed is {@code speed / (1 - 0.6 * 0.91)} = 2.2026 x speed blocks/tick
 * (ice and blue ice stay below that, because the input factor shrinks with the cube of the friction).
 * A jump adds at most 0.4 blocks/tick horizontally, decaying with air drag 0.91.
 *
 * <ul>
 *   <li>{@code average}: the mean distance per packet over {@code window} packets above
 *       {@code terminal x average-margin + jump-allowance}.</li>
 *   <li>{@code peak}: a single packet above {@code terminal + 0.4 (jump) } times {@code peak-margin}.</li>
 * </ul>
 * Skipped: unknown attribute or mount kind, the grace after mounting and after any server correction
 * ({@code VEHICLE_MOVE} from the server, a player teleport), and exempt players. The VehicleCheck's
 * generic 1.2 blocks/tick bound stays the fallback for everything not modelled here.
 */
public final class EntitySpeedCheck extends Check implements PacketCheck, OutboundPacketCheck {

    /** Terminal ground speed per attribute unit: 1 / (1 - 0.6 * 0.91). */
    static final double TERMINAL_FACTOR = 1.0 / (1.0 - 0.6 * 0.91);
    /** Horizontal impulse of a fully charged horse jump. */
    static final double JUMP_IMPULSE = 0.4;
    public static final int DEFAULT_WINDOW = 20;
    public static final double DEFAULT_AVERAGE_MARGIN = 1.1;
    public static final double DEFAULT_JUMP_ALLOWANCE = 0.3;
    public static final double DEFAULT_PEAK_MARGIN = 1.15;
    public static final int DEFAULT_GRACE_PACKETS = 20;
    /** Upper bound of tracked mounts per player (attributes of entities the player can see). */
    static final int MAX_TRACKED = 128;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("entityspeed", CheckCategory.MOVEMENT)
            .displayName("EntitySpeed")
            .description("Ridden horse faster than its own speed attribute allows")
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(6.0)
                    .withSetbackVl(-1.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.VEHICLE, ExemptionCause.PORTAL)
            .build();

    private int window = DEFAULT_WINDOW;
    private double averageMargin = DEFAULT_AVERAGE_MARGIN;
    private double jumpAllowance = DEFAULT_JUMP_ALLOWANCE;
    private double peakMargin = DEFAULT_PEAK_MARGIN;
    private int gracePackets = DEFAULT_GRACE_PACKETS;

    /** Horse-like mounts the server spawned (entity id -> movement speed, NaN = not yet known). */
    private final Map<Integer, Double> mounts = new HashMap<>();

    private int judgedVehicle = Integer.MIN_VALUE;
    private boolean lastKnown;
    private double lastX;
    private double lastZ;
    private int grace;
    private double[] distances = new double[DEFAULT_WINDOW];
    private int count;
    private int head;
    private double sum;

    public EntitySpeedCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int w = options.getInt("window", DEFAULT_WINDOW);
        window = w >= 5 && w <= 200 ? w : DEFAULT_WINDOW;
        averageMargin = Math.max(1.0, options.getDouble("average-margin", DEFAULT_AVERAGE_MARGIN));
        jumpAllowance = Math.max(0.0, options.getDouble("jump-allowance", DEFAULT_JUMP_ALLOWANCE));
        peakMargin = Math.max(1.0, options.getDouble("peak-margin", DEFAULT_PEAK_MARGIN));
        int g = options.getInt("grace-packets", DEFAULT_GRACE_PACKETS);
        gracePackets = g >= 0 && g <= 200 ? g : DEFAULT_GRACE_PACKETS;
        distances = new double[window];
        clearWindow();
    }

    @Override
    protected void onReset() {
        clearWindow();
        lastKnown = false;
    }

    // ------------------------------------------------------------------ server state

    @Override
    public void onPacketSend(PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            if (isHorseLike(packet.getEntityType())) {
                onMountSpawn(packet.getEntityId());
            }
        } else if (type == PacketType.Play.Server.UPDATE_ATTRIBUTES) {
            WrapperPlayServerUpdateAttributes packet = new WrapperPlayServerUpdateAttributes(event);
            if (!mounts.containsKey(packet.getEntityId()) || packet.getProperties() == null) {
                return;
            }
            List<AttributeTracker.Entry> entries = new ArrayList<>();
            for (WrapperPlayServerUpdateAttributes.Property property : packet.getProperties()) {
                AttributeTracker.Entry entry = AttributeTracker.convert(property);
                if (entry != null && AttributeState.MOVEMENT_SPEED.equals(entry.name())) {
                    entries.add(entry);
                }
            }
            for (AttributeTracker.Entry entry : entries) {
                AttributeState state = new AttributeState();
                state.setAttribute(entry.name(), entry.base(), entry.modifiers());
                onMountSpeed(packet.getEntityId(), state.value(AttributeState.MOVEMENT_SPEED));
            }
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            int[] ids = new WrapperPlayServerDestroyEntities(event).getEntityIds();
            if (ids != null) {
                for (int id : ids) {
                    mounts.remove(id);
                }
            }
        } else if (type == PacketType.Play.Server.VEHICLE_MOVE || type == PacketType.Play.Server.PLAYER_POSITION_AND_LOOK) {
            onServerCorrection();
        } else if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN) {
            mounts.clear();
            onServerCorrection();
        }
    }

    static boolean isHorseLike(EntityType type) {
        return type == EntityTypes.HORSE || type == EntityTypes.DONKEY || type == EntityTypes.MULE
                || type == EntityTypes.SKELETON_HORSE || type == EntityTypes.ZOMBIE_HORSE;
    }

    /** Primitive entry point (tests): the server spawned a horse-like mount. */
    void onMountSpawn(int entityId) {
        if (mounts.size() >= MAX_TRACKED && !mounts.containsKey(entityId)) {
            return;
        }
        mounts.put(entityId, Double.NaN);
    }

    /** Primitive entry point (tests): the mount's effective movement speed attribute. */
    void onMountSpeed(int entityId, double speed) {
        if (mounts.containsKey(entityId) && Double.isFinite(speed) && speed >= 0.0) {
            mounts.put(entityId, speed);
            if (entityId == judgedVehicle) {
                // A speed change (saddle-up, effect, plugin) restarts the averaging window.
                clearWindow();
            }
        }
    }

    /** Primitive entry point (tests): the server moved the vehicle or the player. */
    void onServerCorrection() {
        lastKnown = false;
        grace = gracePackets;
        clearWindow();
    }

    // ------------------------------------------------------------------ judging

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.VEHICLE_MOVE) {
            Vector3d position = new WrapperPlayClientVehicleMove(event).getPosition();
            if (position != null) {
                onVehicleMove(position.getX(), position.getZ());
            }
        }
    }

    /** Primitive entry point (tests): one client vehicle position. */
    void onVehicleMove(double x, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(z)) {
            return;
        }
        boolean hadLast = lastKnown;
        double dx = x - lastX;
        double dz = z - lastZ;
        lastX = x;
        lastZ = z;
        lastKnown = true;
        int vehicle = player.vehicle().inVehicle() ? player.vehicle().vehicleEntityId() : Integer.MIN_VALUE;
        if (vehicle != judgedVehicle) {
            judgedVehicle = vehicle;
            clearWindow();
            grace = Math.max(grace, gracePackets);
            return;
        }
        Double speed = vehicle == Integer.MIN_VALUE ? null : mounts.get(vehicle);
        if (speed == null || speed.isNaN() || !hadLast || isExempt()) {
            clearWindow();
            return;
        }
        if (grace > 0) {
            grace--;
            return;
        }
        double distance = Math.hypot(dx, dz);
        double terminal = speed * TERMINAL_FACTOR;
        double peakLimit = (terminal + JUMP_IMPULSE) * peakMargin;
        if (distance > peakLimit) {
            flag("peak moved=" + MovementOptions.number(distance) + " max=" + MovementOptions.number(peakLimit)
                    + " speed-attribute=" + MovementOptions.number(speed));
        }
        push(distance);
        if (count < window) {
            return;
        }
        double average = sum / count;
        double averageLimit = terminal * averageMargin + jumpAllowance;
        if (average > averageLimit) {
            flag("average moved=" + MovementOptions.number(average) + " max=" + MovementOptions.number(averageLimit)
                    + " over " + count + " packets, speed-attribute=" + MovementOptions.number(speed));
            clearWindow();
        } else {
            lowerBuffer();
        }
    }

    private void push(double distance) {
        if (count == distances.length) {
            sum -= distances[head];
        } else {
            count++;
        }
        distances[head] = distance;
        sum += distance;
        head = (head + 1) % distances.length;
    }

    private void clearWindow() {
        count = 0;
        head = 0;
        sum = 0.0;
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
