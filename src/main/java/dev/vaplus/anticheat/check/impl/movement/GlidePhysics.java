package dev.vaplus.anticheat.check.impl.movement;

/**
 * One vanilla elytra glide tick ({@code LivingEntity#updateFallFlyingMovement}, 1.21.x, read from the
 * client code; the pre-1.21.2 {@code travel} branch computes the same terms). No input is applied
 * while gliding: the next movement depends only on the previous movement, the look direction and
 * gravity. Firework boosts are not part of it.
 *
 * <pre>
 * look = view vector(yaw, pitch); lookH = |look.xz|; speedH = |v.xz|; c = cos²(pitch)
 * v.y += g × (-1 + 0.75 c)
 * if v.y &lt; 0 and lookH &gt; 0:     d = -0.1 v.y c;               v += (look.x d/lookH, d, look.z d/lookH)
 * if pitch &lt; 0 and lookH &gt; 0:   d = speedH × -sin(pitch) × 0.04; v += (-look.x d/lookH, 3.2 d, -look.z d/lookH)
 * if lookH &gt; 0:                 v.xz += (look.xz / lookH × speedH - v.xz) × 0.1
 * v *= (0.99, 0.98, 0.99)
 * </pre>
 */
final class GlidePhysics {

    private static final double HORIZONTAL_DRAG = 0.99f;
    private static final double VERTICAL_DRAG = 0.98f;

    private GlidePhysics() {
    }

    /**
     * Predicts the next movement into {@code out} ({x, y, z}).
     *
     * @param pitch degrees, positive = looking down (Minecraft convention)
     */
    static void next(double vx, double vy, double vz, float yaw, float pitch, double gravity, double[] out) {
        double yawRadians = Math.toRadians(yaw);
        double pitchRadians = Math.toRadians(pitch);
        double cosPitch = Math.cos(pitchRadians);
        double lookX = -Math.sin(yawRadians) * cosPitch;
        double lookZ = Math.cos(yawRadians) * cosPitch;
        double lookH = Math.sqrt(lookX * lookX + lookZ * lookZ);
        double speedH = Math.sqrt(vx * vx + vz * vz);
        double c = cosPitch * cosPitch;

        vy += gravity * (-1.0 + c * 0.75);
        if (vy < 0.0 && lookH > 0.0) {
            double d = vy * -0.1 * c;
            vx += lookX * d / lookH;
            vy += d;
            vz += lookZ * d / lookH;
        }
        if (pitchRadians < 0.0 && lookH > 0.0) {
            double d = speedH * -Math.sin(pitchRadians) * 0.04;
            vx += -lookX * d / lookH;
            vy += d * 3.2;
            vz += -lookZ * d / lookH;
        }
        if (lookH > 0.0) {
            vx += (lookX / lookH * speedH - vx) * 0.1;
            vz += (lookZ / lookH * speedH - vz) * 0.1;
        }
        out[0] = vx * HORIZONTAL_DRAG;
        out[1] = vy * VERTICAL_DRAG;
        out[2] = vz * HORIZONTAL_DRAG;
    }
}
