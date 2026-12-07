package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.NBTString;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.world.mirror.ArrayColumnStorage;
import dev.vaplus.anticheat.world.mirror.BlockKey;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ContainerHider (anti-ESP: roofed containers are sent as a fake block until seen)")
class ContainerHiderTest {

    private static final ClientVersion VERSION = ClientVersion.V_1_21;
    private static final int AIR = 0;
    private static final int STONE = 1;
    private static final int CHEST = 2;
    private static final int DEEPSLATE = 3;
    /** Stone from y=0 to y=19, air above (two sections, world from y=0 to y=31). */
    private static final int SURFACE = 20;

    private static final BlockStateResolver RESOLVER = id -> switch (id) {
        case AIR -> new BlockSnapshot(VanillaBlocks.AIR, VanillaBlocks.properties(VanillaBlocks.AIR), true);
        case STONE -> new BlockSnapshot(VanillaBlocks.STONE, VanillaBlocks.properties(VanillaBlocks.STONE), true);
        case CHEST -> new BlockSnapshot(new BlockKey("minecraft:chest"), VanillaBlocks.DEFAULT_PROPERTIES, true);
        case DEEPSLATE -> new BlockSnapshot(new BlockKey("minecraft:deepslate"), VanillaBlocks.DEFAULT_PROPERTIES, true);
        default -> BlockSnapshot.UNKNOWN;
    };

    record Sent(int x, int y, int z, int state) {
    }

    private record Fixture(PlayerData viewer, WorldMirror world, ArrayColumnStorage storage, ContainerHider hider,
                           ContainerHiderState state, List<Sent> blocks, List<NBTCompound> tiles) {

        void at(double x, double y, double z) {
            viewer.movement().applyPosition(x, y, z);
            viewer.movement().applyPosition(x, y, z);
        }

        void tick(int ticks) {
            for (int i = 0; i < ticks; i++) {
                viewer.onClientTick();
            }
        }

        void set(int x, int y, int z, int stateId) {
            storage.setStateId(x, y, z, stateId);
        }

        /** The chunk as the server would send it, built from the mirror column, with the given tiles. */
        Column chunk(TileEntity... tileEntities) {
            BaseChunk[] sections = new BaseChunk[2];
            for (int index = 0; index < 2; index++) {
                Chunk_v1_18 section = new Chunk_v1_18(VERSION);
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            section.getChunkData().set(x, y, z, storage.stateId(x, index * 16 + y, z));
                        }
                    }
                }
                sections[index] = section;
            }
            return new Column(0, 0, true, sections, tileEntities);
        }

        Column send(TileEntity... tileEntities) {
            return hider.onChunk(viewer, chunk(tileEntities), 0, VERSION);
        }
    }

    private static Fixture fixture() {
        SimulationModule simulation = new SimulationModule(RESOLVER);
        VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
        List<Sent> blocks = new ArrayList<>();
        List<NBTCompound> tiles = new ArrayList<>();
        ContainerHider.BlockSender sender = new ContainerHider.BlockSender() {
            @Override
            public void block(PlayerData viewer, int x, int y, int z, int stateId) {
                blocks.add(new Sent(x, y, z, stateId));
            }

            @Override
            public void blockEntity(PlayerData viewer, int x, int y, int z, int tileType, NBTCompound data) {
                tiles.add(data);
            }
        };
        AntiEspModule antiEsp = new AntiEspModule(simulation, visibility, (v, id, x, y, z, yaw, pitch, g) -> { },
                viewer -> true, name -> switch (name) {
                    case "stone" -> STONE;
                    case "deepslate" -> DEEPSLATE;
                    case "air" -> AIR;
                    default -> -1;
                }, sender);
        TestContexts.Harness harness = TestContexts.builder().module(simulation).module(visibility).module(antiEsp).build();
        PlayerData viewer = harness.newPlayer();
        WorldMirror world = viewer.component(simulation.worldMirrorKey());
        ArrayColumnStorage storage = new ArrayColumnStorage(0, 32).fillLayers(0, SURFACE - 1, STONE)
                .fillLayers(SURFACE, 31, AIR);
        world.loadColumn(0, 0, storage);
        return new Fixture(viewer, world, storage, antiEsp.containerHider(), viewer.component(antiEsp.containersKey()),
                blocks, tiles);
    }

    private static TileEntity tile(int x, int y, int z, NBTCompound data) {
        return new TileEntity((byte) (((x & 15) << 4) | (z & 15)), (short) y, 7, data);
    }

    @Test
    @DisplayName("a chest buried in stone is sent as stone, without its tile entity")
    void buriedChestIsHidden() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.at(8.5, SURFACE, 8.5);

        Column patched = f.send(tile(5, 10, 5, new NBTCompound()));

        assertNotNull(patched);
        assertEquals(STONE, patched.getChunks()[0].getBlockId(5, 10, 5));
        assertEquals(0, patched.getTileEntities().length);
        assertTrue(f.state().hidden(5, 10, 5));
        assertEquals(CHEST, f.world().stateId(5, 10, 5), "the mirror keeps the real block");
    }

    @Test
    @DisplayName("a chest in a cave becomes air; an exposed shaft to the viewer reveals it")
    void caveChestRevealedBySight() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.set(6, 10, 5, AIR);
        f.at(12.5, SURFACE, 12.5);

        Column patched = f.send(tile(5, 10, 5, new NBTCompound()));
        assertNotNull(patched);
        assertEquals(AIR, patched.getChunks()[0].getBlockId(5, 10, 5));

        f.tick(8);
        assertTrue(f.state().hidden(5, 10, 5), "still walled off from the viewer");
        assertEquals(List.of(), f.blocks());

        for (int y = 11; y < SURFACE; y++) {
            f.set(5, y, 5, AIR);
        }
        f.at(5.5, SURFACE + 2, 5.5);
        f.tick(4);
        assertFalse(f.state().hidden(5, 10, 5));
        assertEquals(List.of(new Sent(5, 10, 5, CHEST)), f.blocks());
    }

    @Test
    @DisplayName("walking close reveals a container even without sight (the client must collide with it)")
    void safeDistanceReveals() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.at(8.5, SURFACE, 8.5);
        f.send(tile(5, 10, 5, new NBTCompound()));

        f.at(5.5, 13.0, 5.5);
        f.tick(4);
        assertFalse(f.state().hidden(5, 10, 5));
        assertEquals(1, f.blocks().size());
    }

    @Test
    @DisplayName("a container under the open sky is never hidden")
    void skyExposedStays() {
        Fixture f = fixture();
        f.set(5, SURFACE, 5, CHEST);
        f.at(14.5, SURFACE + 8, 14.5);

        assertNull(f.send(tile(5, SURFACE, 5, new NBTCompound())));
        assertFalse(f.state().hidden(5, SURFACE, 5));
    }

    @Test
    @DisplayName("a container within the safe distance is sent unchanged")
    void closeStays() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.at(5.5, 12.0, 5.5);

        assertNull(f.send(tile(5, 10, 5, new NBTCompound())));
    }

    @Test
    @DisplayName("block-entity updates are stored while hidden and sent with the reveal")
    void tileDataFollowsReveal() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.at(8.5, SURFACE, 8.5);
        f.send(tile(5, 10, 5, new NBTCompound()));

        NBTCompound named = new NBTCompound();
        named.setTag("CustomName", new NBTString("loot"));
        assertTrue(f.hider().onBlockEntityData(f.viewer(), 5, 10, 5, 7, named));

        f.at(5.5, 13.0, 5.5);
        f.tick(4);
        assertEquals(List.of(named), f.tiles());
        assertFalse(f.hider().onBlockEntityData(f.viewer(), 5, 10, 5, 7, named), "revealed: passes through");
    }

    @Test
    @DisplayName("a spectator viewer gets every hidden container back")
    void spectatorRevealsAll() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.at(8.5, SURFACE, 8.5);
        f.send(tile(5, 10, 5, new NBTCompound()));
        f.viewer().abilities().applyGameMode(GameMode.SPECTATOR);
        f.tick(1);

        assertEquals(0, f.state().hiddenCount());
        assertEquals(1, f.blocks().size());
    }

    @Test
    @DisplayName("a resent chunk forgets the previous hidden entries")
    void resendForgets() {
        Fixture f = fixture();
        f.set(5, 10, 5, CHEST);
        f.at(8.5, SURFACE, 8.5);
        f.send(tile(5, 10, 5, new NBTCompound()));
        f.set(5, 10, 5, STONE);
        assertNull(f.send());

        assertEquals(0, f.state().hiddenCount());
    }

    @Test
    @DisplayName("blocks that are not containers are never touched")
    void otherTilesStay() {
        Fixture f = fixture();
        f.at(8.5, SURFACE, 8.5);

        assertNull(f.send(tile(5, 10, 5, new NBTCompound())));
    }
}
