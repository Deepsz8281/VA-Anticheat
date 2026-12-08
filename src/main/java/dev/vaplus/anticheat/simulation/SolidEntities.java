package dev.vaplus.anticheat.simulation;

import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;

import java.util.Locale;

/**
 * Entities near the viewer that change its movement in ways the engine does not model (owner
 * thread only, no allocation on the hot path):
 * <ul>
 *   <li>living entities push the player ({@code Entity#push}, up to 0.05 blocks per tick and
 *       entity), more than the speed tolerance;</li>
 *   <li>boats, rafts, minecarts, shulkers and happy ghasts can be stood on, the floor scan only sees
 *       blocks.</li>
 * </ul>
 * Armor stands, items, projectiles, displays and other entities neither push nor carry and are
 * not tracked.
 */
public final class SolidEntities {

    static final int MAX_TRACKED = 256;
    /** Horizontal distance (centre to player centre) within which an entity counts as near. */
    public static final double NEAR_HORIZONTAL = 2.0;
    /** Happy ghasts and ghasts are 4 blocks wide. */
    public static final double NEAR_HORIZONTAL_LARGE = 3.0;
    /** Entity feet this far below the player still count (standing on a 4 block tall ghast). */
    public static final double NEAR_BELOW = 5.0;
    /** Entity feet this far above the player feet still count. */
    public static final double NEAR_ABOVE = 2.5;

    private final int[] ids = new int[MAX_TRACKED];
    private final double[] x = new double[MAX_TRACKED];
    private final double[] y = new double[MAX_TRACKED];
    private final double[] z = new double[MAX_TRACKED];
    private final boolean[] large = new boolean[MAX_TRACKED];
    private int size;

    /** Whether an entity of this type pushes the player or can carry it. */
    public static boolean relevant(EntityType type) {
        if (type == null || type == EntityTypes.ARMOR_STAND) {
            return false;
        }
        if (type == EntityTypes.PLAYER || type.isInstanceOf(EntityTypes.LIVINGENTITY)
                || type.isInstanceOf(EntityTypes.MINECART_ABSTRACT)) {
            return true;
        }
        String name = type.getName().getKey().toLowerCase(Locale.ROOT);
        return name.endsWith("boat") || name.endsWith("raft") || name.contains("minecart");
    }

    static boolean large(EntityType type) {
        if (type == null) {
            return false;
        }
        String name = type.getName().getKey().toLowerCase(Locale.ROOT);
        return name.endsWith("ghast");
    }

    public void spawn(int entityId, EntityType type, double px, double py, double pz) {
        if (!relevant(type)) {
            remove(entityId);
            return;
        }
        int index = indexOf(entityId);
        if (index < 0) {
            if (size >= MAX_TRACKED) {
                return;
            }
            index = size++;
            ids[index] = entityId;
        }
        large[index] = large(type);
        x[index] = px;
        y[index] = py;
        z[index] = pz;
    }

    public void moveTo(int entityId, double px, double py, double pz) {
        int index = indexOf(entityId);
        if (index >= 0) {
            x[index] = px;
            y[index] = py;
            z[index] = pz;
        }
    }

    public void moveBy(int entityId, double dx, double dy, double dz) {
        int index = indexOf(entityId);
        if (index >= 0) {
            x[index] += dx;
            y[index] += dy;
            z[index] += dz;
        }
    }

    public void remove(int entityId) {
        int index = indexOf(entityId);
        if (index < 0) {
            return;
        }
        int last = --size;
        ids[index] = ids[last];
        x[index] = x[last];
        y[index] = y[last];
        z[index] = z[last];
        large[index] = large[last];
    }

    public void clear() {
        size = 0;
    }

    public int size() {
        return size;
    }

    /**
     * Whether a tracked entity is close enough to the segment from {@code (fromX, fromY, fromZ)} to
     * {@code (toX, toY, toZ)} to push or carry the player.
     */
    public boolean near(double fromX, double fromY, double fromZ, double toX, double toY, double toZ) {
        double minX = Math.min(fromX, toX);
        double maxX = Math.max(fromX, toX);
        double minZ = Math.min(fromZ, toZ);
        double maxZ = Math.max(fromZ, toZ);
        double minY = Math.min(fromY, toY);
        double maxY = Math.max(fromY, toY);
        for (int i = 0; i < size; i++) {
            double range = large[i] ? NEAR_HORIZONTAL_LARGE : NEAR_HORIZONTAL;
            if (x[i] < minX - range || x[i] > maxX + range || z[i] < minZ - range || z[i] > maxZ + range) {
                continue;
            }
            if (y[i] < minY - NEAR_BELOW || y[i] > maxY + NEAR_ABOVE) {
                continue;
            }
            return true;
        }
        return false;
    }

    private int indexOf(int entityId) {
        for (int i = 0; i < size; i++) {
            if (ids[i] == entityId) {
                return i;
            }
        }
        return -1;
    }
}
