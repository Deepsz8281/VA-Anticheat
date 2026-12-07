package dev.vaplus.anticheat.obfuscation;

import dev.vaplus.anticheat.check.CheckOptions;

/**
 * Options of the anti-ESP player hider, read from {@code checks.esp.options} (the ESP check's
 * section: detection and prevention of the same cheat live together, like x-ray). All distances in
 * blocks, all times in client ticks.
 *
 * @param enabled     {@code hide-players}
 * @param minDistance {@code hide-min-distance}: closer players are never hidden (footsteps, melee)
 * @param maxDistance {@code hide-max-distance}: farther players are not judged and stay visible
 * @param margin      {@code hide-margin}: the target box grows by this much before the sight test
 * @param delayTicks  {@code hide-delay-ticks}: a player must stay out of sight this long to be hidden
 * @param interval    {@code hide-interval}: ticks between two evaluations
 * @param maxRays     {@code hide-max-rays}: sight rays per evaluation and viewer (CPU budget)
 */
public record PlayerHiderSettings(boolean enabled, double minDistance, double maxDistance, double margin,
                                  int delayTicks, int interval, int maxRays) {

    public static final PlayerHiderSettings DEFAULT =
            new PlayerHiderSettings(true, 8.0, 64.0, 1.5, 10, 2, 600);

    public static final PlayerHiderSettings DISABLED =
            new PlayerHiderSettings(false, 8.0, 64.0, 1.5, 10, 2, 600);

    public static PlayerHiderSettings from(CheckOptions options) {
        PlayerHiderSettings d = DEFAULT;
        double min = options.getDouble("hide-min-distance", d.minDistance);
        double max = options.getDouble("hide-max-distance", d.maxDistance);
        double margin = options.getDouble("hide-margin", d.margin);
        int delay = options.getInt("hide-delay-ticks", d.delayTicks);
        int interval = options.getInt("hide-interval", d.interval);
        int rays = options.getInt("hide-max-rays", d.maxRays);
        min = Double.isFinite(min) && min >= 2.0 && min <= 128.0 ? min : d.minDistance;
        max = Double.isFinite(max) && max > min && max <= 512.0 ? max : Math.max(min + 1.0, d.maxDistance);
        return new PlayerHiderSettings(
                options.getBoolean("hide-players", d.enabled),
                min,
                max,
                Double.isFinite(margin) && margin >= 0.0 && margin <= 8.0 ? margin : d.margin,
                delay >= 0 && delay <= 200 ? delay : d.delayTicks,
                interval >= 1 && interval <= 20 ? interval : d.interval,
                rays >= 9 && rays <= 100_000 ? rays : d.maxRays);
    }
}
