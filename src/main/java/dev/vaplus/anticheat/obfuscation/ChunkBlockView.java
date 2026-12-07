package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import dev.vaplus.anticheat.world.BlockSight;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

/**
 * Block states for the neighbour test: the chunk's own sections (original column, not the
 * patched copy) and the player's mirror for everything outside the chunk.
 */
final class ChunkBlockView implements BlockView {

    private final BaseChunk[] sections;
    private final int minY;
    private final int chunkX;
    private final int chunkZ;
    private final WorldMirror mirror;

    ChunkBlockView(Column column, int minY, WorldMirror mirror) {
        this.sections = column.getChunks();
        this.minY = minY;
        this.chunkX = column.getX();
        this.chunkZ = column.getZ();
        this.mirror = mirror;
    }

    @Override
    public int stateId(int x, int y, int z) {
        if ((x >> 4) == chunkX && (z >> 4) == chunkZ) {
            int offset = y - minY;
            if (offset < 0) {
                return UNKNOWN_STATE;
            }
            int index = offset >> 4;
            if (index >= sections.length || sections[index] == null) {
                return UNKNOWN_STATE;
            }
            return sections[index].getBlockId(x & 15, offset & 15, z & 15);
        }
        return mirror.stateId(x, y, z);
    }

    @Override
    public boolean opaque(int stateId) {
        if (stateId < 0) {
            return false;
        }
        BlockSnapshot snapshot = mirror.resolver().resolve(stateId);
        return snapshot != null && snapshot.known() && BlockSight.obscures(snapshot);
    }
}
