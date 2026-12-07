package dev.vaplus.anticheat.check.impl.inventory;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.Locale;

/**
 * InventoryManager / InventoryCleaner: sorting or cleaning the player's own inventory (window 0) by a
 * machine. ChestStealer judges container windows only; this check covers the own inventory, which
 * the vanilla client opens without telling the server.
 *
 * <p>Counted clicks: shift-click ({@code QUICK_MOVE}), hotbar swap ({@code SWAP}) and drop
 * ({@code THROW}), the moves sorters and cleaners use. Plain pickups are left out (a human drags and
 * drops with them quickly).
 * <ul>
 *   <li>{@code burst}: at least {@code max-clicks-per-tick} counted clicks in one client tick for
 *       {@code burst-ticks} ticks in a row. A human clicks at most a few times per second.</li>
 *   <li>{@code cadence}: {@code min-samples} successive click intervals between ticks (same-tick
 *       clicks are skipped; gaps up to
 *       {@code max-gap-ticks}) with mean at most {@code max-mean-interval-ticks} and standard
 *       deviation at most {@code max-stddev-ticks}: a timed loop, not a hand.</li>
 * </ul>
 * Experimental, like ChestStealer.
 */
public final class InventoryManagerCheck extends Check implements PacketCheck {

    /**
     * Vanilla shift-double-click sends a QUICK_MOVE for every matching slot in one frame, and
     * Mouse Tweaks drags send one per slot crossed: one tick with many clicks is human, several
     * ticks in a row with 5+ each are not.
     */
    public static final int DEFAULT_MAX_CLICKS_PER_TICK = 5;
    public static final int DEFAULT_BURST_TICKS = 3;
    public static final int DEFAULT_MIN_SAMPLES = 10;
    public static final double DEFAULT_MAX_MEAN_INTERVAL_TICKS = 3.0;
    public static final double DEFAULT_MAX_STDDEV_TICKS = 0.3;
    public static final int DEFAULT_MAX_GAP_TICKS = 10;
    static final int SAMPLES = 32;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("inventorymanager", CheckCategory.INVENTORY)
            .displayName("InventoryManager")
            .description("Sorting or cleaning the own inventory inhumanly fast or evenly")
            .defaults(CheckDefaults.of(CheckCategory.INVENTORY)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.25)
                    .withBufferMax(6.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.GAMEMODE_CHANGE)
            .build();

    private int maxClicksPerTick = DEFAULT_MAX_CLICKS_PER_TICK;
    private int burstTicks = DEFAULT_BURST_TICKS;
    private int minSamples = DEFAULT_MIN_SAMPLES;
    private double maxMeanInterval = DEFAULT_MAX_MEAN_INTERVAL_TICKS;
    private double maxStddev = DEFAULT_MAX_STDDEV_TICKS;
    private int maxGapTicks = DEFAULT_MAX_GAP_TICKS;

    private long tick = Long.MIN_VALUE;
    private int clicksThisTick;
    private int burstRun;
    private long lastBurstTick = Long.MIN_VALUE / 2;
    private long lastClickTick = Long.MIN_VALUE / 2;
    private final int[] intervals = new int[SAMPLES];
    private int count;

    public InventoryManagerCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int perTick = options.getInt("max-clicks-per-tick", DEFAULT_MAX_CLICKS_PER_TICK);
        maxClicksPerTick = perTick >= 3 && perTick <= 50 ? perTick : DEFAULT_MAX_CLICKS_PER_TICK;
        int burst = options.getInt("burst-ticks", DEFAULT_BURST_TICKS);
        burstTicks = burst >= 1 && burst <= 40 ? burst : DEFAULT_BURST_TICKS;
        int samples = options.getInt("min-samples", DEFAULT_MIN_SAMPLES);
        minSamples = samples >= 4 && samples <= SAMPLES ? samples : DEFAULT_MIN_SAMPLES;
        double mean = options.getDouble("max-mean-interval-ticks", DEFAULT_MAX_MEAN_INTERVAL_TICKS);
        maxMeanInterval = Double.isFinite(mean) && mean > 0.0 && mean <= 20.0 ? mean : DEFAULT_MAX_MEAN_INTERVAL_TICKS;
        double deviation = options.getDouble("max-stddev-ticks", DEFAULT_MAX_STDDEV_TICKS);
        maxStddev = Double.isFinite(deviation) && deviation >= 0.0 && deviation <= 10.0 ? deviation : DEFAULT_MAX_STDDEV_TICKS;
        int gap = options.getInt("max-gap-ticks", DEFAULT_MAX_GAP_TICKS);
        maxGapTicks = gap >= 2 && gap <= 100 ? gap : DEFAULT_MAX_GAP_TICKS;
    }

    @Override
    protected void onReset() {
        count = 0;
        burstRun = 0;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.CLICK_WINDOW) {
            return;
        }
        WrapperPlayClientClickWindow click = new WrapperPlayClientClickWindow(event);
        WrapperPlayClientClickWindow.WindowClickType type = click.getWindowClickType();
        if (click.getWindowId() == 0 && (type == WrapperPlayClientClickWindow.WindowClickType.QUICK_MOVE
                || type == WrapperPlayClientClickWindow.WindowClickType.SWAP
                || type == WrapperPlayClientClickWindow.WindowClickType.THROW)) {
            onClick();
        }
    }

    /** Primitive entry point (tests): one counted click in the player inventory. */
    void onClick() {
        if (isExempt()) {
            return;
        }
        long now = player.clientTicks();
        burst(now);
        cadence(now);
    }

    private void burst(long now) {
        if (now != tick) {
            tick = now;
            clicksThisTick = 0;
        }
        if (++clicksThisTick != maxClicksPerTick) {
            return;
        }
        burstRun = now == lastBurstTick + 1 ? burstRun + 1 : 1;
        lastBurstTick = now;
        if (burstRun >= burstTicks) {
            burstRun = 0;
            flag("burst " + maxClicksPerTick + "+ inventory clicks per tick for " + burstTicks + " ticks");
        }
    }

    private void cadence(long now) {
        long gap = now - lastClickTick;
        if (gap == 0) {
            // Same-tick clicks (shift-double-click, drags, scroll-wheel mods) belong to the burst
            // signal; as zero intervals they would fake a perfectly even cadence.
            return;
        }
        lastClickTick = now;
        if (gap > maxGapTicks) {
            count = 0;
            return;
        }
        System.arraycopy(intervals, 0, intervals, 1, SAMPLES - 1);
        intervals[0] = (int) gap;
        count = Math.min(SAMPLES, count + 1);
        if (count < minSamples) {
            return;
        }
        double mean = 0.0;
        for (int i = 0; i < minSamples; i++) {
            mean += intervals[i];
        }
        mean /= minSamples;
        double variance = 0.0;
        for (int i = 0; i < minSamples; i++) {
            double d = intervals[i] - mean;
            variance += d * d;
        }
        double deviation = Math.sqrt(variance / minSamples);
        if (mean <= maxMeanInterval && deviation <= maxStddev) {
            count = 0;
            flag(String.format(Locale.ROOT, "cadence %d inventory clicks %.2f ticks apart (stddev %.2f)",
                    minSamples, mean, deviation));
        }
    }

    private void flag(String details) {
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }
}
