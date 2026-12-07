package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Per-viewer state of the {@link ContainerHider}: the containers this viewer was sent as a fake
 * block, with what is needed to send the real one later. Owner-thread confined.
 */
public final class ContainerHiderState {

    /** One hidden container. */
    static final class Hidden {
        final int x;
        final int y;
        final int z;
        final int realState;
        int tileType;
        NBTCompound tileData;

        Hidden(int x, int y, int z, int realState, int tileType, NBTCompound tileData) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.realState = realState;
            this.tileType = tileType;
            this.tileData = tileData;
        }
    }

    final Map<Long, Hidden> hidden = new HashMap<>();
    long ticks;

    static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    Hidden get(int x, int y, int z) {
        return hidden.isEmpty() ? null : hidden.get(key(x, y, z));
    }

    Hidden remove(int x, int y, int z) {
        return hidden.isEmpty() ? null : hidden.remove(key(x, y, z));
    }

    /** Forgets every hidden container of one chunk (unloaded or resent). */
    void dropChunk(int chunkX, int chunkZ) {
        if (hidden.isEmpty()) {
            return;
        }
        Iterator<Hidden> iterator = hidden.values().iterator();
        while (iterator.hasNext()) {
            Hidden entry = iterator.next();
            if ((entry.x >> 4) == chunkX && (entry.z >> 4) == chunkZ) {
                iterator.remove();
            }
        }
    }

    List<Hidden> snapshot() {
        return new ArrayList<>(hidden.values());
    }

    /** Whether the block at this position is currently sent as a fake block (tests, diagnostics). */
    public boolean hidden(int x, int y, int z) {
        return get(x, y, z) != null;
    }

    /** Number of containers currently hidden from this viewer (tests, diagnostics). */
    public int hiddenCount() {
        return hidden.size();
    }

    void clear() {
        hidden.clear();
    }
}
