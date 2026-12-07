package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.entity.EntityPositionData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import dev.vaplus.anticheat.check.CheckRegistry;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.impl.world.EspCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.pipeline.ClientTickListener;
import dev.vaplus.anticheat.pipeline.OutboundTracker;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * Anti-ESP / anti-freecam prevention for players: other players the viewer cannot see are parked
 * far away on the client, so ESP, tracers, radars and freecam show nothing where they really are.
 *
 * <h2>How</h2>
 * Every {@code hide-interval} client ticks of the viewer, each other player within
 * {@code hide-max-distance} is tested with {@link SightProbe} (eye and both third-person camera
 * points, target box grown by {@code hide-margin} plus its speed). A player out of sight for
 * {@code hide-delay-ticks} is moved with an {@code ENTITY_POSITION_SYNC} to a point
 * {@link #FAKE_OFFSET} blocks away; its position packets are then withheld. Once it could be seen
 * again, a position sync with its real position, rotation and ground flag puts it back. Players
 * spawned out of sight are spawned at the fake point directly.
 *
 * <p>The 1.21.2+ client snaps (no interpolation) when a position sync moves an entity more than 64
 * blocks, so neither the parking nor the return is visible. Older clients would glide for three
 * ticks, so the hider only runs when server and client are both 1.21.2+.
 *
 * <h2>Never hidden</h2>
 * Players closer than {@code hide-min-distance} (melee, footsteps), glowing players (vanilla shows
 * their outline through walls), riders and ridden players (the client places passengers with their
 * vehicle), and everything while the viewer is a spectator, bypasses, has no known position, or
 * while prevention is paused under server load. A riding viewer looks from its tracked vehicle; only
 * a vehicle the viewer was never sent switches hiding off. Unmirrored blocks count as see-through.
 *
 * <p>Known vanilla differences: name tags of hidden, non-sneaking players are not drawn through
 * walls, and their client-side footsteps are not heard beyond {@code hide-min-distance}.
 *
 * <p>Install after every tracker that reads entity movement: withheld packets have already been seen
 * by them (the real position is tracked in {@link NearbyPlayers}), later trackers skip them.
 */
public final class PlayerHider implements OutboundTracker, ClientTickListener {

    /** Moves one entity on the viewer's client, past every packet listener. */
    @FunctionalInterface
    public interface EntityMover {
        void move(PlayerData viewer, int entityId, double x, double y, double z, float yaw, float pitch,
                  boolean onGround);
    }

    public static final EntityMover PACKET_MOVER = (viewer, entityId, x, y, z, yaw, pitch, onGround) ->
            viewer.transport().sendSilently(new WrapperPlayServerEntityPositionSync(entityId,
                    new EntityPositionData(new Vector3d(x, y, z), new Vector3d(0.0, 0.0, 0.0), yaw, pitch),
                    onGround));

    /** Server and client must both speak 1.21.2+ (position sync with the far-distance snap). */
    public static final Predicate<PlayerData> VERSION_SUPPORTED = viewer -> {
        ClientVersion client = viewer.clientVersion();
        if (client == null || client.isOlderThan(ClientVersion.V_1_21_2)) {
            return false;
        }
        PacketEventsAPI<?> api = PacketEvents.getAPI();
        return api != null && api.getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_21_2);
    };

    /** Hidden players are parked this far (x axis) from the viewer: beyond every render distance. */
    public static final double FAKE_OFFSET = 4096.0;

    private static final int FLAG_GLOWING = 0x40;

    private final ComponentKey<PlayerHiderState> stateKey;
    private final ComponentKey<NearbyPlayers> nearbyKey;
    private final ComponentKey<WorldMirror> worldKey;
    private final EntityMover mover;
    private final Predicate<PlayerData> supported;

    private volatile Cached cached;

    private record Cached(CheckSettings source, PlayerHiderSettings settings) {
    }

    /** Owner-thread scratch (the hider is shared, the arrays are only used inside one call). */
    private static final ThreadLocal<double[]> LOOK = ThreadLocal.withInitial(() -> new double[3]);
    private static final ThreadLocal<double[]> EYES = ThreadLocal.withInitial(() -> new double[SightProbe.MAX_EYES * 3]);

    public PlayerHider(ComponentKey<PlayerHiderState> stateKey, ComponentKey<NearbyPlayers> nearbyKey,
                       ComponentKey<WorldMirror> worldKey, EntityMover mover, Predicate<PlayerData> supported) {
        this.stateKey = Objects.requireNonNull(stateKey, "stateKey");
        this.nearbyKey = Objects.requireNonNull(nearbyKey, "nearbyKey");
        this.worldKey = Objects.requireNonNull(worldKey, "worldKey");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.supported = Objects.requireNonNull(supported, "supported");
    }

    // ------------------------------------------------------------------ outbound packets

    @Override
    public void onSend(PlayerData viewer, PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            if (packet.getEntityType() == EntityTypes.PLAYER
                    && onPlayerSpawn(viewer, packet.getEntityId(), packet.getYaw(), packet.getPitch())) {
                packet.setPosition(fakePosition(viewer));
                event.setLastUsedWrapper(packet);
                event.markForReEncode(true);
            }
        } else if (type == PacketType.Play.Server.SPAWN_PLAYER) {
            WrapperPlayServerSpawnPlayer packet = new WrapperPlayServerSpawnPlayer(event);
            if (onPlayerSpawn(viewer, packet.getEntityId(), packet.getYaw(), packet.getPitch())) {
                packet.setPosition(fakePosition(viewer));
                event.setLastUsedWrapper(packet);
                event.markForReEncode(true);
            }
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE) {
            WrapperPlayServerEntityRelativeMove packet = new WrapperPlayServerEntityRelativeMove(event);
            cancelIf(event, onMove(viewer, packet.getEntityId(), false, 0.0f, 0.0f, packet.isOnGround()));
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION) {
            WrapperPlayServerEntityRelativeMoveAndRotation packet =
                    new WrapperPlayServerEntityRelativeMoveAndRotation(event);
            cancelIf(event, onMove(viewer, packet.getEntityId(), true, packet.getYaw(), packet.getPitch(),
                    packet.isOnGround()));
        } else if (type == PacketType.Play.Server.ENTITY_ROTATION) {
            WrapperPlayServerEntityRotation packet = new WrapperPlayServerEntityRotation(event);
            onRotation(viewer, packet.getEntityId(), packet.getYaw(), packet.getPitch(), packet.isOnGround());
        } else if (type == PacketType.Play.Server.ENTITY_TELEPORT) {
            WrapperPlayServerEntityTeleport packet = new WrapperPlayServerEntityTeleport(event);
            cancelIf(event, onMove(viewer, packet.getEntityId(), true, packet.getYaw(), packet.getPitch(),
                    packet.isOnGround()));
        } else if (type == PacketType.Play.Server.ENTITY_POSITION_SYNC) {
            WrapperPlayServerEntityPositionSync packet = new WrapperPlayServerEntityPositionSync(event);
            cancelIf(event, onMove(viewer, packet.getId(), true, packet.getValues().getYaw(),
                    packet.getValues().getPitch(), packet.isOnGround()));
        } else if (type == PacketType.Play.Server.ENTITY_METADATA) {
            WrapperPlayServerEntityMetadata packet = new WrapperPlayServerEntityMetadata(event);
            for (EntityData<?> data : packet.getEntityMetadata()) {
                if (data.getIndex() == 0 && data.getValue() instanceof Number flags) {
                    onGlowing(viewer, packet.getEntityId(), (flags.intValue() & FLAG_GLOWING) != 0);
                }
            }
        } else if (type == PacketType.Play.Server.SET_PASSENGERS) {
            WrapperPlayServerSetPassengers packet = new WrapperPlayServerSetPassengers(event);
            onPassengers(viewer, packet.getEntityId(), packet.getPassengers());
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            WrapperPlayServerDestroyEntities packet = new WrapperPlayServerDestroyEntities(event);
            for (int entityId : packet.getEntityIds()) {
                onDestroy(viewer, entityId);
            }
        } else if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN) {
            viewer.component(stateKey).clear();
        }
    }

    private static void cancelIf(PacketSendEvent event, boolean cancel) {
        if (cancel) {
            event.setCancelled(true);
        }
    }

    private static Vector3d fakePosition(PlayerData viewer) {
        return new Vector3d(viewer.movement().x() + FAKE_OFFSET, viewer.movement().y(), viewer.movement().z());
    }

    /**
     * Primitive entry point (tests): a player entity was spawned for the viewer (its real position is
     * already in {@link NearbyPlayers}).
     *
     * @return whether the spawn must be sent at the fake position instead
     */
    boolean onPlayerSpawn(PlayerData viewer, int entityId, float yaw, float pitch) {
        PlayerHiderState state = viewer.component(stateKey);
        PlayerHiderState.Target target = new PlayerHiderState.Target(entityId);
        target.yaw = yaw;
        target.pitch = pitch;
        state.targets.put(entityId, target);
        PlayerHiderSettings settings = settings(viewer);
        if (!active(viewer, settings)) {
            return false;
        }
        NearbyPlayers nearby = viewer.component(nearbyKey);
        int index = nearby.indexOf(entityId);
        if (index < 0) {
            return false;
        }
        WorldMirror world = viewer.component(worldKey);
        double[] eyes = EYES.get();
        int eyeCount = eyes(viewer, world, nearby, eyes);
        if (eyeCount == 0) {
            return false;
        }
        if (judge(state, target, settings, nearby, index, world, eyes, eyeCount, new int[1]) != Sight.HIDDEN) {
            return false;
        }
        target.hidden = true;
        return true;
    }

    /**
     * Primitive entry point (tests): a position packet for an entity.
     *
     * @return whether the packet must be withheld (the entity is hidden from this viewer)
     */
    boolean onMove(PlayerData viewer, int entityId, boolean hasRotation, float yaw, float pitch, boolean onGround) {
        PlayerHiderState.Target target = viewer.component(stateKey).targets.get(entityId);
        if (target == null) {
            return false;
        }
        if (hasRotation) {
            target.yaw = yaw;
            target.pitch = pitch;
        }
        target.onGround = onGround;
        return target.hidden;
    }

    /** Primitive entry point (tests): a rotation-only packet (always delivered). */
    void onRotation(PlayerData viewer, int entityId, float yaw, float pitch, boolean onGround) {
        PlayerHiderState.Target target = viewer.component(stateKey).targets.get(entityId);
        if (target != null) {
            target.yaw = yaw;
            target.pitch = pitch;
            target.onGround = onGround;
        }
    }

    /** Primitive entry point (tests): the glowing flag of an entity changed. */
    void onGlowing(PlayerData viewer, int entityId, boolean glowing) {
        PlayerHiderState.Target target = viewer.component(stateKey).targets.get(entityId);
        if (target == null) {
            return;
        }
        target.glowing = glowing;
        if (glowing && target.hidden) {
            reveal(viewer, target);
        }
    }

    /** Primitive entry point (tests): the server set the passengers of a vehicle. */
    void onPassengers(PlayerData viewer, int vehicleId, int[] passengerIds) {
        PlayerHiderState state = viewer.component(stateKey);
        if (passengerIds == null || passengerIds.length == 0) {
            state.passengers.remove(vehicleId);
            return;
        }
        state.passengers.put(vehicleId, passengerIds.clone());
        revealIfHidden(viewer, state, vehicleId);
        for (int passenger : passengerIds) {
            revealIfHidden(viewer, state, passenger);
        }
    }

    /** Primitive entry point (tests): the entity left the viewer's world. */
    void onDestroy(PlayerData viewer, int entityId) {
        PlayerHiderState state = viewer.component(stateKey);
        state.targets.remove(entityId);
        state.passengers.remove(entityId);
    }

    private void revealIfHidden(PlayerData viewer, PlayerHiderState state, int entityId) {
        PlayerHiderState.Target target = state.targets.get(entityId);
        if (target != null && target.hidden) {
            reveal(viewer, target);
        }
    }

    // ------------------------------------------------------------------ client ticks

    @Override
    public void onClientTick(PlayerData viewer) {
        PlayerHiderState state = viewer.component(stateKey);
        state.ticks++;
        if (state.targets.isEmpty()) {
            return;
        }
        PlayerHiderSettings settings = settings(viewer);
        if (!active(viewer, settings)) {
            revealAll(viewer, state);
            return;
        }
        if (state.ticks % settings.interval() != 0) {
            return;
        }
        NearbyPlayers nearby = viewer.component(nearbyKey);
        WorldMirror world = viewer.component(worldKey);
        double[] eyes = EYES.get();
        int eyeCount = eyes(viewer, world, nearby, eyes);
        if (eyeCount == 0) {
            // Where the viewer looks from is unknown: show everything rather than guess.
            revealAll(viewer, state);
            return;
        }
        int size = nearby.size();
        if (size == 0) {
            return;
        }
        int[] rays = new int[1];
        int start = Math.floorMod(state.cursor, size);
        int next = start;
        for (int step = 0; step < size; step++) {
            int index = (start + step) % size;
            next = index;
            if (!nearby.isPlayer(index)) {
                continue;
            }
            PlayerHiderState.Target target = state.targets.get(nearby.id(index));
            if (target == null) {
                continue;
            }
            Sight sight = judge(state, target, settings, nearby, index, world, eyes, eyeCount, rays);
            if (sight == Sight.BUDGET) {
                break;
            }
            next = index + 1;
            if (sight == Sight.HIDDEN) {
                if (!target.hidden) {
                    if (target.occludedSince < 0) {
                        target.occludedSince = state.ticks;
                    }
                    if (state.ticks - target.occludedSince >= settings.delayTicks()) {
                        hide(viewer, target);
                    }
                }
            } else {
                target.occludedSince = -1;
                if (target.hidden) {
                    reveal(viewer, target, nearby, index);
                }
            }
        }
        state.cursor = next;
    }

    /** Eye height of a rider above its vehicle's box top (generous: covers boats to camels). */
    static final double RIDER_EYE_ABOVE_VEHICLE = 1.62;

    /**
     * The viewer's eye points, or 0 when they are unknown. Riders send no positions of their own,
     * so their eyes are taken from the tracked vehicle (above its box and at its middle); a vehicle
     * the viewer was never sent counts as unknown. Riding is therefore no way to switch hiding off.
     */
    private static int eyes(PlayerData viewer, WorldMirror world, NearbyPlayers nearby, double[] eyes) {
        if (!viewer.vehicle().inVehicle()) {
            return viewer.movement().positionKnown() ? SightProbe.eyes(viewer, world, LOOK.get(), eyes) : 0;
        }
        int index = nearby.indexOf(viewer.vehicle().vehicleEntityId());
        if (index < 0) {
            return 0;
        }
        double x = nearby.x(index);
        double y = nearby.y(index);
        double z = nearby.z(index);
        double top = nearby.height(index);
        eyes[0] = x;
        eyes[1] = y + top + RIDER_EYE_ABOVE_VEHICLE;
        eyes[2] = z;
        eyes[3] = x;
        eyes[4] = y + Math.max(0.5, top * 0.5) + 0.5;
        eyes[5] = z;
        return 2;
    }

    private enum Sight { VISIBLE, HIDDEN, BUDGET }

    private Sight judge(PlayerHiderState state, PlayerHiderState.Target target, PlayerHiderSettings settings,
                        NearbyPlayers nearby, int index, WorldMirror world, double[] eyes, int eyeCount,
                        int[] rays) {
        double x = nearby.x(index);
        double y = nearby.y(index);
        double z = nearby.z(index);
        double height = nearby.height(index);
        double dx = x - eyes[0];
        double dy = y + height * 0.5 - eyes[1];
        double dz = z - eyes[2];
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (target.glowing || distance < settings.minDistance() || distance > settings.maxDistance()
                || state.riding(target.id) || state.carrying(target.id)) {
            return Sight.VISIBLE;
        }
        if (rays[0] + 9 * eyeCount > settings.maxRays()) {
            return Sight.BUDGET;
        }
        double grow = settings.margin() + nearby.lastStep(index) * settings.interval();
        double half = nearby.halfWidth(index) + grow;
        boolean visible = SightProbe.visible(world, eyes, eyeCount,
                x - half, y - grow, z - half, x + half, y + height + grow, z + half, rays);
        return visible ? Sight.VISIBLE : Sight.HIDDEN;
    }

    private void hide(PlayerData viewer, PlayerHiderState.Target target) {
        target.hidden = true;
        Vector3d fake = fakePosition(viewer);
        mover.move(viewer, target.id, fake.getX(), fake.getY(), fake.getZ(), target.yaw, target.pitch, false);
    }

    private void reveal(PlayerData viewer, PlayerHiderState.Target target) {
        NearbyPlayers nearby = viewer.component(nearbyKey);
        int index = nearby.indexOf(target.id);
        if (index >= 0) {
            reveal(viewer, target, nearby, index);
        } else {
            target.hidden = false;
            target.occludedSince = -1;
        }
    }

    private void reveal(PlayerData viewer, PlayerHiderState.Target target, NearbyPlayers nearby, int index) {
        target.hidden = false;
        target.occludedSince = -1;
        mover.move(viewer, target.id, nearby.x(index), nearby.y(index), nearby.z(index), target.yaw,
                target.pitch, target.onGround);
    }

    private void revealAll(PlayerData viewer, PlayerHiderState state) {
        for (PlayerHiderState.Target target : state.targets.values()) {
            target.occludedSince = -1;
            if (target.hidden) {
                reveal(viewer, target);
            }
        }
    }

    // ------------------------------------------------------------------ settings

    private boolean active(PlayerData viewer, PlayerHiderSettings settings) {
        return settings.enabled()
                && supported.test(viewer)
                && !viewer.bypassing()
                && !viewer.context().governor().preventionPaused()
                && viewer.abilities().gameMode() != GameMode.SPECTATOR;
    }

    /** The ESP check's options, parsed once per settings instance (a reload creates a new one). */
    PlayerHiderSettings settings(PlayerData viewer) {
        CheckRegistry registry = viewer.context().checks();
        int slot = registry.slotOf(EspCheck.DESCRIPTOR);
        if (slot < 0) {
            return PlayerHiderSettings.DISABLED;
        }
        CheckSettings source;
        try {
            source = registry.settings(slot);
        } catch (IllegalStateException notReady) {
            return PlayerHiderSettings.DISABLED;
        }
        Cached current = cached;
        if (current != null && current.source() == source) {
            return current.settings();
        }
        PlayerHiderSettings parsed = PlayerHiderSettings.from(source.options());
        cached = new Cached(source, parsed);
        return parsed;
    }
}
