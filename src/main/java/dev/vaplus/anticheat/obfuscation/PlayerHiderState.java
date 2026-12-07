package dev.vaplus.anticheat.obfuscation;

import java.util.HashMap;
import java.util.Map;

/**
 * Per-viewer state of the {@link PlayerHider}: the other players this viewer was sent, their last
 * rotation (needed to place them back), whether they are currently parked out of sight, and the
 * vehicle links the server announced. Owner-thread confined like the rest of {@code PlayerData}.
 */
public final class PlayerHiderState {

    /** One other player as this viewer knows it. */
    static final class Target {
        final int id;
        float yaw;
        float pitch;
        boolean onGround = true;
        boolean glowing;
        boolean hidden;
        /** Client tick since which the target has been out of sight, or -1. */
        long occludedSince = -1;

        Target(int id) {
            this.id = id;
        }
    }

    final Map<Integer, Target> targets = new HashMap<>();
    /** Vehicle id to its passenger ids, from {@code SET_PASSENGERS}. */
    final Map<Integer, int[]> passengers = new HashMap<>();
    long ticks;
    int cursor;

    Target target(int id) {
        return targets.computeIfAbsent(id, Target::new);
    }

    boolean riding(int id) {
        for (int[] list : passengers.values()) {
            for (int passenger : list) {
                if (passenger == id) {
                    return true;
                }
            }
        }
        return false;
    }

    boolean carrying(int id) {
        int[] list = passengers.get(id);
        return list != null && list.length > 0;
    }

    /** Whether the player with this entity id is currently parked out of sight (tests, diagnostics). */
    public boolean hidden(int entityId) {
        Target target = targets.get(entityId);
        return target != null && target.hidden;
    }

    /** Number of players currently hidden from this viewer (tests, diagnostics). */
    public int hiddenCount() {
        int count = 0;
        for (Target target : targets.values()) {
            if (target.hidden) {
                count++;
            }
        }
        return count;
    }

    void clear() {
        targets.clear();
        passengers.clear();
    }
}
