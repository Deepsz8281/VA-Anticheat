package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import dev.vaplus.anticheat.check.CheckRegistry;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.impl.world.XrayCheck;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.pipeline.ClientTickListener;
import dev.vaplus.anticheat.pipeline.OutboundTracker;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;

/**
 * Anti-ESP / anti-freecam prevention for underground storage: chests, barrels, shulker boxes,
 * ender chests and spawners under a roof are sent as a fake block until the viewer could see them.
 * Storage ESP, x-ray and freecam then find nothing in buried bases and stashes.
 *
 * <h2>Hiding</h2>
 * When a chunk is sent, every tile entity whose block is in {@code container-blocks} and has an
 * opaque block somewhere above it in its column is hidden unless the viewer is within
 * {@code container-safe-distance} or could see it ({@link SightProbe}, box grown by
 * {@code container-margin}). Beyond {@code container-max-distance} it is hidden without a test.
 * A container walled in on all six sides by opaque blocks becomes {@code container-fake-block}
 * ({@code container-fake-block-deep} below y=0), any other becomes air. Its tile entity is left out
 * of the chunk and kept for later. Sky-exposed containers are never touched (vanilla draws barrels
 * at any distance).
 *
 * <h2>Revealing</h2>
 * Every {@code container-interval} ticks each hidden container within the safe distance (grown by
 * the viewer's speed times its latency) or in sight is sent with its real state and tile data
 * (past every listener: the mirror already holds the real block). While hidden, block-entity
 * updates are stored instead of sent and block actions (chest lids) are withheld. A real server
 * change of the block, a resent or unloaded chunk, or a world change forget it.
 *
 * <p>The movement engine and every check keep reading the real world: the mirror is fed before this
 * transformer runs. The safe distance makes sure the client always has the real block before it
 * can touch it. Off for spectators, bypassing players and while prevention is paused (everything
 * hidden is revealed then).
 */
public final class ContainerHider implements OutboundTracker, ClientTickListener {

    /** Sends real blocks back to one viewer, past every packet listener. */
    public interface BlockSender {
        void block(PlayerData viewer, int x, int y, int z, int stateId);

        void blockEntity(PlayerData viewer, int x, int y, int z, int tileType, NBTCompound data);
    }

    public static final BlockSender PACKET_SENDER = new BlockSender() {
        @Override
        public void block(PlayerData viewer, int x, int y, int z, int stateId) {
            viewer.transport().sendSilently(new WrapperPlayServerBlockChange(new Vector3i(x, y, z), stateId));
        }

        @Override
        public void blockEntity(PlayerData viewer, int x, int y, int z, int tileType, NBTCompound data) {
            viewer.transport().sendSilently(new WrapperPlayServerBlockEntityData(new Vector3i(x, y, z), tileType, data));
        }
    };

    private static final int MAX_LAG_TICKS = 20;

    private final ComponentKey<ContainerHiderState> stateKey;
    private final ComponentKey<WorldMirror> worldKey;
    private final ToIntFunction<String> stateIds;
    private final BlockSender sender;

    private volatile Cached cached;

    /** Settings and the block tables derived from them, per settings instance and resolver. */
    private static final class Cached {
        final CheckSettings source;
        final ContainerHiderSettings settings;
        final BlockStateResolver resolver;
        /** 0 = not resolved yet, 1 = container, 2 = other. Benign races: every writer agrees. */
        final byte[] containers = new byte[OreStates.STATE_TABLE_SIZE];
        final int fakeSolid;
        final int fakeDeep;
        final int air;

        Cached(CheckSettings source, ContainerHiderSettings settings, BlockStateResolver resolver,
               ToIntFunction<String> stateIds) {
            this.source = source;
            this.settings = settings;
            this.resolver = resolver;
            int solid = stateIds.applyAsInt(settings.fakeBlock());
            int deep = stateIds.applyAsInt(settings.fakeBlockDeep());
            int airState = stateIds.applyAsInt("air");
            this.air = airState >= 0 ? airState : 0;
            this.fakeSolid = solid >= 0 ? solid : this.air;
            this.fakeDeep = deep >= 0 ? deep : this.fakeSolid;
        }

        boolean container(int stateId) {
            if (stateId < 0 || stateId >= containers.length) {
                return false;
            }
            byte known = containers[stateId];
            if (known == 0) {
                BlockSnapshot block = resolver.resolve(stateId);
                known = block.known() && settings.matches(block.key().value()) ? (byte) 1 : (byte) 2;
                containers[stateId] = known;
            }
            return known == 1;
        }
    }

    private static final ThreadLocal<double[]> LOOK = ThreadLocal.withInitial(() -> new double[3]);
    private static final ThreadLocal<double[]> EYES = ThreadLocal.withInitial(() -> new double[SightProbe.MAX_EYES * 3]);

    public ContainerHider(ComponentKey<ContainerHiderState> stateKey, ComponentKey<WorldMirror> worldKey,
                          ToIntFunction<String> stateIds, BlockSender sender) {
        this.stateKey = Objects.requireNonNull(stateKey, "stateKey");
        this.worldKey = Objects.requireNonNull(worldKey, "worldKey");
        this.stateIds = Objects.requireNonNull(stateIds, "stateIds");
        this.sender = Objects.requireNonNull(sender, "sender");
    }

    // ------------------------------------------------------------------ outbound packets

    @Override
    public void onSend(PlayerData viewer, PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.CHUNK_DATA) {
            WrapperPlayServerChunkData wrapper = event.getLastUsedWrapper() instanceof WrapperPlayServerChunkData last
                    ? last
                    : new WrapperPlayServerChunkData(event);
            Column patched = onChunk(viewer, wrapper.getColumn(), event.getUser().getMinWorldHeight(), version(event));
            if (patched != null) {
                wrapper.setColumn(patched);
                event.setLastUsedWrapper(wrapper);
                event.markForReEncode(true);
            }
            return;
        }
        ContainerHiderState state = viewer.component(stateKey);
        if (type == PacketType.Play.Server.UNLOAD_CHUNK) {
            WrapperPlayServerUnloadChunk packet = new WrapperPlayServerUnloadChunk(event);
            state.dropChunk(packet.getChunkX(), packet.getChunkZ());
        } else if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN) {
            state.clear();
        } else if (state.hidden.isEmpty()) {
            return;
        } else if (type == PacketType.Play.Server.BLOCK_CHANGE) {
            Vector3i position = new WrapperPlayServerBlockChange(event).getBlockPosition();
            state.remove(position.getX(), position.getY(), position.getZ());
        } else if (type == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
            for (WrapperPlayServerMultiBlockChange.EncodedBlock block : new WrapperPlayServerMultiBlockChange(event).getBlocks()) {
                state.remove(block.getX(), block.getY(), block.getZ());
            }
        } else if (type == PacketType.Play.Server.BLOCK_ENTITY_DATA) {
            WrapperPlayServerBlockEntityData packet = new WrapperPlayServerBlockEntityData(event);
            Vector3i position = packet.getPosition();
            if (onBlockEntityData(viewer, position.getX(), position.getY(), position.getZ(), packet.getType(),
                    packet.getNBT())) {
                event.setCancelled(true);
            }
        } else if (type == PacketType.Play.Server.BLOCK_ACTION) {
            Vector3i position = new WrapperPlayServerBlockAction(event).getBlockPosition();
            if (state.get(position.getX(), position.getY(), position.getZ()) != null) {
                event.setCancelled(true);
            }
        }
    }

    private static ClientVersion version(PacketSendEvent event) {
        ServerVersion server = event.getServerVersion();
        return server != null
                ? server.toClientVersion()
                : com.github.retrooper.packetevents.PacketEvents.getAPI().getServerManager()
                        .getVersion().toClientVersion();
    }

    /**
     * Primitive entry point (tests): a block-entity update.
     *
     * @return whether it must be withheld (stored for the reveal instead)
     */
    boolean onBlockEntityData(PlayerData viewer, int x, int y, int z, int tileType, NBTCompound data) {
        ContainerHiderState.Hidden hidden = viewer.component(stateKey).get(x, y, z);
        if (hidden == null) {
            return false;
        }
        hidden.tileType = tileType;
        hidden.tileData = data;
        return true;
    }

    /**
     * Primitive entry point (tests): a full chunk is about to be sent (the mirror already holds it).
     *
     * @return the column to send instead, or {@code null} to send it unchanged
     */
    Column onChunk(PlayerData viewer, Column column, int minY, ClientVersion version) {
        if (column == null) {
            return null;
        }
        ContainerHiderState state = viewer.component(stateKey);
        state.dropChunk(column.getX(), column.getZ());
        if (!column.isFullChunk()) {
            return null;
        }
        TileEntity[] tiles = column.getTileEntities();
        BaseChunk[] sections = column.getChunks();
        if (tiles == null || tiles.length == 0 || sections == null || sections.length == 0) {
            return null;
        }
        WorldMirror world = viewer.component(worldKey);
        Cached tables = tables(viewer, world);
        ContainerHiderSettings settings = tables.settings;
        if (!active(viewer, settings) || settings.maxPerChunk() <= 0) {
            return null;
        }
        ChunkBlockView view = new ChunkBlockView(column, minY, world);
        MovementState movement = viewer.movement();
        boolean positionKnown = movement.positionKnown();
        double[] eyes = EYES.get();
        int eyeCount = positionKnown ? SightProbe.eyes(viewer, world, LOOK.get(), eyes) : 0;
        int[] rays = new int[1];
        int baseX = column.getX() << 4;
        int baseZ = column.getZ() << 4;
        int topY = minY + sections.length * 16 - 1;

        BaseChunk[] patched = null;
        List<TileEntity> kept = null;
        int hiddenCount = 0;
        for (int i = 0; i < tiles.length; i++) {
            TileEntity tile = tiles[i];
            boolean hide = false;
            int x = 0;
            int y = 0;
            int z = 0;
            int realState = -1;
            if (tile != null && hiddenCount < settings.maxPerChunk()) {
                int packed = tile.getPackedByte();
                x = baseX + ((packed >> 4) & 15);
                z = baseZ + (packed & 15);
                y = tile.getYShort();
                int index = (y - minY) >> 4;
                if (y >= minY && index < sections.length && sections[index] instanceof Chunk_v1_18 section) {
                    realState = section.getBlockId(x & 15, (y - minY) & 15, z & 15);
                    hide = tables.container(realState) && roofed(view, x, y, z, topY)
                            && !visibleAtSend(world, settings, positionKnown, eyes, eyeCount, x, y, z, rays);
                }
            }
            if (!hide) {
                if (kept != null) {
                    kept.add(tile);
                }
                continue;
            }
            if (kept == null) {
                kept = new ArrayList<>(tiles.length);
                for (int j = 0; j < i; j++) {
                    kept.add(tiles[j]);
                }
            }
            if (patched == null) {
                patched = sections.clone();
            }
            int index = (y - minY) >> 4;
            if (patched[index] == sections[index]) {
                patched[index] = OreObfuscation.copyOf((Chunk_v1_18) sections[index], version);
            }
            int fake = enclosed(view, x, y, z) ? (y < 0 ? tables.fakeDeep : tables.fakeSolid) : tables.air;
            ((Chunk_v1_18) patched[index]).getChunkData().set(x & 15, (y - minY) & 15, z & 15, fake);
            state.hidden.put(ContainerHiderState.key(x, y, z),
                    new ContainerHiderState.Hidden(x, y, z, realState, tile.getType(), tile.getNBT()));
            hiddenCount++;
        }
        if (patched == null) {
            return null;
        }
        return OreObfuscation.withSections(column, patched, kept.toArray(new TileEntity[0]));
    }

    /** Whether an opaque block lies anywhere above the position in its column. */
    private static boolean roofed(BlockView view, int x, int y, int z, int topY) {
        for (int above = y + 1; above <= topY; above++) {
            int state = view.stateId(x, above, z);
            if (state != BlockView.UNKNOWN_STATE && view.opaque(state)) {
                return true;
            }
        }
        return false;
    }

    private static boolean enclosed(BlockView view, int x, int y, int z) {
        return opaque(view, x + 1, y, z) && opaque(view, x - 1, y, z) && opaque(view, x, y + 1, z)
                && opaque(view, x, y - 1, z) && opaque(view, x, y, z + 1) && opaque(view, x, y, z - 1);
    }

    private static boolean opaque(BlockView view, int x, int y, int z) {
        int state = view.stateId(x, y, z);
        return state != BlockView.UNKNOWN_STATE && view.opaque(state);
    }

    /** Sight decision while the chunk is sent; an exhausted ray budget keeps the block visible. */
    private static boolean visibleAtSend(WorldMirror world, ContainerHiderSettings settings, boolean positionKnown,
                                         double[] eyes, int eyeCount, int x, int y, int z, int[] rays) {
        if (!positionKnown) {
            // Joining: hidden until the first reveal pass knows where the player stands.
            return false;
        }
        double distance = distance(eyes, x, y, z);
        if (distance <= settings.safeDistance()) {
            return true;
        }
        if (distance > settings.maxDistance()) {
            return false;
        }
        if (rays[0] + SightProbe.BLOCK_RAYS * eyeCount > settings.maxRays()) {
            return true;
        }
        return SightProbe.visibleBlock(world, eyes, eyeCount, x, y, z, settings.margin(), rays);
    }

    private static double distance(double[] eyes, int x, int y, int z) {
        double dx = x + 0.5 - eyes[0];
        double dy = y + 0.5 - eyes[1];
        double dz = z + 0.5 - eyes[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // ------------------------------------------------------------------ client ticks

    @Override
    public void onClientTick(PlayerData viewer) {
        ContainerHiderState state = viewer.component(stateKey);
        state.ticks++;
        if (state.hidden.isEmpty()) {
            return;
        }
        WorldMirror world = viewer.component(worldKey);
        ContainerHiderSettings settings = tables(viewer, world).settings;
        if (!active(viewer, settings)) {
            for (ContainerHiderState.Hidden hidden : state.snapshot()) {
                reveal(viewer, state, hidden);
            }
            return;
        }
        MovementState movement = viewer.movement();
        if (state.ticks % settings.interval() != 0 || !movement.positionKnown()) {
            return;
        }
        double[] eyes = EYES.get();
        int eyeCount = SightProbe.eyes(viewer, world, LOOK.get(), eyes);
        double speed = Math.sqrt(square(movement.x() - movement.lastX()) + square(movement.y() - movement.lastY())
                + square(movement.z() - movement.lastZ()));
        long rtt = Math.max(viewer.acks().rttMillis(), viewer.acks().smoothedRttMillis());
        long lagTicks = rtt < 0 ? MAX_LAG_TICKS : Math.min(MAX_LAG_TICKS, (rtt + 49) / 50);
        double safe = settings.safeDistance() + Math.min(speed, 4.0) * (settings.interval() + lagTicks + 2);
        double m = settings.margin();
        int[] rays = new int[1];
        for (ContainerHiderState.Hidden hidden : state.snapshot()) {
            double distance = distance(eyes, hidden.x, hidden.y, hidden.z);
            boolean show = distance <= safe;
            if (!show && distance <= settings.maxDistance()
                    && rays[0] + SightProbe.BLOCK_RAYS * eyeCount <= settings.maxRays()) {
                show = SightProbe.visibleBlock(world, eyes, eyeCount, hidden.x, hidden.y, hidden.z, m, rays);
            }
            if (show) {
                reveal(viewer, state, hidden);
            }
        }
    }

    private static double square(double value) {
        return value * value;
    }

    private void reveal(PlayerData viewer, ContainerHiderState state, ContainerHiderState.Hidden hidden) {
        state.remove(hidden.x, hidden.y, hidden.z);
        sender.block(viewer, hidden.x, hidden.y, hidden.z, hidden.realState);
        if (hidden.tileData != null && !hidden.tileData.isEmpty()) {
            sender.blockEntity(viewer, hidden.x, hidden.y, hidden.z, hidden.tileType, hidden.tileData);
        }
    }

    // ------------------------------------------------------------------ settings

    private static boolean active(PlayerData viewer, ContainerHiderSettings settings) {
        return settings.enabled()
                && !viewer.bypassing()
                && !viewer.context().governor().preventionPaused()
                && viewer.abilities().gameMode() != GameMode.SPECTATOR;
    }

    private Cached tables(PlayerData viewer, WorldMirror world) {
        CheckSettings source = null;
        CheckRegistry registry = viewer.context().checks();
        int slot = registry.slotOf(XrayCheck.DESCRIPTOR);
        if (slot >= 0) {
            try {
                source = registry.settings(slot);
            } catch (IllegalStateException notReady) {
                source = null;
            }
        }
        BlockStateResolver resolver = world.resolver();
        Cached current = cached;
        if (current != null && current.source == source && current.resolver == resolver) {
            return current;
        }
        ContainerHiderSettings settings = source == null ? ContainerHiderSettings.DISABLED
                : ContainerHiderSettings.from(source.options());
        Cached created = new Cached(source, settings, resolver, stateIds);
        cached = created;
        return created;
    }
}
