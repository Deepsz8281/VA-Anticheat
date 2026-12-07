package dev.vaplus.anticheat.obfuscation;

import dev.vaplus.anticheat.check.impl.world.FreecamCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.player.state.PoseState;
import dev.vaplus.anticheat.world.BlockSight;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

/**
 * Generous "could this viewer see that box" test shared by the anti-ESP transformers.
 *
 * <p>Prevention must never hide something a vanilla client would draw, so every doubt counts as
 * visible: rays are cast from the eye <em>and</em> from both third-person camera positions (up to
 * {@link #CAMERA_DISTANCE} blocks behind and in front of the eye, pulled in by walls), to the centre
 * and the eight corners of the target box (already grown by the caller's margin). One ray that is
 * not {@link BlockSight.Occlusion#OCCLUDED} — including {@link BlockSight.Occlusion#UNKNOWN} for
 * unmirrored blocks — makes the box visible. Owner thread only (the arrays are per call site).
 */
final class SightProbe {

    /** Vanilla third-person camera distance. */
    static final double CAMERA_DISTANCE = 4.0;
    /** Eye height while swimming or gliding. */
    static final double LOW_EYE_HEIGHT = 0.4;
    /** At most eye + two camera points, as x/y/z triples. */
    static final int MAX_EYES = 3;

    private static final double CAMERA_STEP = 0.5;

    private SightProbe() {
    }

    /**
     * Writes the viewer's eye and third-person camera points into {@code out} (x, y, z triples, at
     * least {@code 3 * MAX_EYES} long) and returns how many were written.
     */
    static int eyes(PlayerData viewer, WorldMirror world, double[] look, double[] out) {
        MovementState movement = viewer.movement();
        PoseState pose = viewer.pose();
        double height = pose.gliding() || pose.swimming() ? LOW_EYE_HEIGHT
                : pose.sneaking() ? FreecamCheck.SNEAKING_EYE_HEIGHT : FreecamCheck.STANDING_EYE_HEIGHT;
        double x = movement.x();
        double y = movement.y() + height;
        double z = movement.z();
        out[0] = x;
        out[1] = y;
        out[2] = z;
        int count = 1;
        if (!movement.rotationKnown()) {
            return count;
        }
        FreecamCheck.direction(movement.yaw(), movement.pitch(), look);
        count = camera(world, x, y, z, -look[0], -look[1], -look[2], out, count);
        return camera(world, x, y, z, look[0], look[1], look[2], out, count);
    }

    /** Walks from the eye along the direction while the cells are free; adds the last free point. */
    private static int camera(WorldMirror world, double x, double y, double z, double dx, double dy, double dz,
                              double[] out, int count) {
        double reached = 0.0;
        for (double distance = CAMERA_STEP; distance <= CAMERA_DISTANCE + 1.0e-9; distance += CAMERA_STEP) {
            BlockSnapshot block = world.getBlock(floor(x + dx * distance), floor(y + dy * distance),
                    floor(z + dz * distance));
            if (!block.known() || BlockSight.obscures(block)) {
                break;
            }
            reached = distance;
        }
        if (reached < 1.0) {
            return count;
        }
        int base = count * 3;
        out[base] = x + dx * reached;
        out[base + 1] = y + dy * reached;
        out[base + 2] = z + dz * reached;
        return count + 1;
    }

    /**
     * Whether any ray from any eye point reaches the box. {@code rays[0]} is increased by the number
     * of rays cast (callers keep a per-tick budget).
     */
    static boolean visible(WorldMirror world, double[] eyes, int eyeCount,
                           double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                           int[] rays) {
        double centerX = (minX + maxX) * 0.5;
        double centerY = (minY + maxY) * 0.5;
        double centerZ = (minZ + maxZ) * 0.5;
        for (int e = 0; e < eyeCount; e++) {
            double ex = eyes[e * 3];
            double ey = eyes[e * 3 + 1];
            double ez = eyes[e * 3 + 2];
            rays[0]++;
            if (open(world, ex, ey, ez, centerX, centerY, centerZ)) {
                return true;
            }
            for (int corner = 0; corner < 8; corner++) {
                rays[0]++;
                if (open(world, ex, ey, ez,
                        (corner & 1) == 0 ? minX : maxX,
                        (corner & 2) == 0 ? minY : maxY,
                        (corner & 4) == 0 ? minZ : maxZ)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Rays {@link #visibleBlock} casts per eye point. */
    static final int BLOCK_RAYS = 14;

    /**
     * Whether any ray from any eye point reaches the block at (x, y, z). The block itself may be
     * solid in the mirror (a chest), so the samples lie outside it: the centres of its six faces
     * pushed out by {@code margin} (at least half a block plus a little) and the corners of the box
     * grown by {@code margin}.
     */
    static boolean visibleBlock(WorldMirror world, double[] eyes, int eyeCount, int x, int y, int z, double margin,
                                int[] rays) {
        double cx = x + 0.5;
        double cy = y + 0.5;
        double cz = z + 0.5;
        double out = Math.max(0.55, 0.5 + margin);
        double half = 0.5 + margin;
        for (int e = 0; e < eyeCount; e++) {
            double ex = eyes[e * 3];
            double ey = eyes[e * 3 + 1];
            double ez = eyes[e * 3 + 2];
            for (int face = 0; face < 6; face++) {
                double sign = (face & 1) == 0 ? out : -out;
                int axis = face >> 1;
                rays[0]++;
                if (open(world, ex, ey, ez, cx + (axis == 0 ? sign : 0.0), cy + (axis == 1 ? sign : 0.0),
                        cz + (axis == 2 ? sign : 0.0))) {
                    return true;
                }
            }
            for (int corner = 0; corner < 8; corner++) {
                rays[0]++;
                if (open(world, ex, ey, ez,
                        (corner & 1) == 0 ? cx - half : cx + half,
                        (corner & 2) == 0 ? cy - half : cy + half,
                        (corner & 4) == 0 ? cz - half : cz + half)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean open(WorldMirror world, double fromX, double fromY, double fromZ,
                                double toX, double toY, double toZ) {
        return BlockSight.lineOfSight(world, fromX, fromY, fromZ, toX, toY, toZ) != BlockSight.Occlusion.OCCLUDED;
    }

    static int floor(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }
}
