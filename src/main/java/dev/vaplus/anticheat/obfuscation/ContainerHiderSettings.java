package dev.vaplus.anticheat.obfuscation;

import dev.vaplus.anticheat.check.CheckOptions;

import java.util.List;
import java.util.Locale;

/**
 * Options of the anti-ESP container hider, read from {@code checks.xray.options} (block
 * information, like the ore obfuscation). Distances in blocks, times in client ticks.
 *
 * @param enabled       {@code hide-containers}
 * @param blocks        {@code container-blocks}: block ids; an entry also matches ids ending in
 *                      {@code _<entry>} ({@code shulker_box} covers every colour)
 * @param maxDistance   {@code container-max-distance}: farther containers are hidden without a
 *                      sight test (vanilla stops drawing chests at 64 blocks)
 * @param margin        {@code container-margin}: the block box grows by this much before the sight test
 * @param safeDistance  {@code container-safe-distance}: always shown this close (plus the viewer's
 *                      speed times its latency), so the client never collides with a block it lacks
 * @param interval      {@code container-interval}: ticks between two reveal passes
 * @param maxRays       {@code container-max-rays}: sight rays per pass and viewer (CPU budget)
 * @param maxPerChunk   {@code container-max-per-chunk}: safety valve for storage-heavy chunks
 * @param fakeBlock     {@code container-fake-block}: shown instead of a container walled in by
 *                      opaque blocks (open containers become air)
 * @param fakeBlockDeep {@code container-fake-block-deep}: the same below y=0
 */
public record ContainerHiderSettings(boolean enabled, List<String> blocks, double maxDistance, double margin,
                                     double safeDistance, int interval, int maxRays, int maxPerChunk,
                                     String fakeBlock, String fakeBlockDeep) {

    public static final List<String> DEFAULT_BLOCKS = List.of("chest", "trapped_chest", "barrel",
            "ender_chest", "shulker_box", "spawner", "hopper", "dropper", "dispenser");

    public static final ContainerHiderSettings DEFAULT = new ContainerHiderSettings(true, DEFAULT_BLOCKS,
            64.0, 1.0, 6.0, 4, 400, 256, "stone", "deepslate");

    public static final ContainerHiderSettings DISABLED = new ContainerHiderSettings(false, DEFAULT_BLOCKS,
            64.0, 1.0, 6.0, 4, 400, 256, "stone", "deepslate");

    public ContainerHiderSettings {
        blocks = blocks.stream().map(ContainerHiderSettings::path).filter(s -> !s.isEmpty()).toList();
    }

    public static ContainerHiderSettings from(CheckOptions options) {
        ContainerHiderSettings d = DEFAULT;
        List<String> blocks = options.getStringList("container-blocks");
        double max = options.getDouble("container-max-distance", d.maxDistance);
        double margin = options.getDouble("container-margin", d.margin);
        double safe = options.getDouble("container-safe-distance", d.safeDistance);
        int interval = options.getInt("container-interval", d.interval);
        int rays = options.getInt("container-max-rays", d.maxRays);
        int perChunk = options.getInt("container-max-per-chunk", d.maxPerChunk);
        safe = Double.isFinite(safe) && safe >= 3.0 && safe <= 32.0 ? safe : d.safeDistance;
        return new ContainerHiderSettings(
                options.getBoolean("hide-containers", d.enabled),
                blocks.isEmpty() ? d.blocks : blocks,
                Double.isFinite(max) && max > safe && max <= 512.0 ? max : Math.max(safe + 1.0, d.maxDistance),
                Double.isFinite(margin) && margin >= 0.0 && margin <= 8.0 ? margin : d.margin,
                safe,
                interval >= 1 && interval <= 20 ? interval : d.interval,
                rays >= 9 && rays <= 100_000 ? rays : d.maxRays,
                perChunk >= 0 && perChunk <= 4096 ? perChunk : d.maxPerChunk,
                options.getString("container-fake-block", d.fakeBlock),
                options.getString("container-fake-block-deep", d.fakeBlockDeep));
    }

    /** Whether a namespaced block id is one of the configured containers. */
    public boolean matches(String blockId) {
        String path = path(blockId);
        for (String entry : blocks) {
            if (path.equals(entry) || path.endsWith("_" + entry)) {
                return true;
            }
        }
        return false;
    }

    private static String path(String id) {
        String value = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        int colon = value.indexOf(':');
        return colon >= 0 ? value.substring(colon + 1) : value;
    }
}
