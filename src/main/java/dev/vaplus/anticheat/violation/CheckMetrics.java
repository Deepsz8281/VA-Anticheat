package dev.vaplus.anticheat.violation;

import dev.vaplus.anticheat.check.CheckRegistry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Per-check flag counters and the number of distinct players behind them.
 *
 * <p>Tuning a false-positive rate needs both numbers: "40 flags" from one player is a different
 * signal than "40 flags from 39 players". Flags are recorded on owner threads, so the counters are
 * lock-free; the distinct-player set is only touched when a violation already happened (never on
 * the legitimate hot path).
 */
public final class CheckMetrics {

    /** One check's counters. */
    public record Entry(String checkId, long flags, int players) {
        /** Flags per distinct player; 0 when nothing was recorded. */
        public double flagsPerPlayer() {
            return players == 0 ? 0.0 : (double) flags / players;
        }
    }

    /**
     * False-positive view of one check ({@code /ac metrics <check>}). A check whose flags come from
     * many players with one flag each behaves like noise (typical false positives); a few players
     * with many flags each look like real cheaters.
     *
     * @param shadowFlags       flags recorded while the check (or the engine) was in shadow mode
     * @param singleFlagPlayers players with exactly one flag
     * @param heavyPlayers      players with at least {@link #HEAVY_FLAGS} flags
     * @param top               the players with the most flags, most first (at most {@link #TOP})
     */
    public record Detail(String checkId, long flags, long shadowFlags, int players, int singleFlagPlayers,
                         int heavyPlayers, List<Map.Entry<UUID, Long>> top) {
        /** Share of flagging players with a single flag (0..1); 0 without players. */
        public double singleFlagShare() {
            return players == 0 ? 0.0 : (double) singleFlagPlayers / players;
        }
    }

    /** Flags from which a player counts as "heavy" in {@link Detail}. */
    public static final int HEAVY_FLAGS = 10;
    /** Players listed in {@link Detail#top()}. */
    public static final int TOP = 5;
    /** Distinct players remembered per check: a busy server must not keep every uuid that flagged. */
    static final int MAX_PLAYERS = 2_000;

    private final int slots;
    private final LongAdder[] flags;
    private final LongAdder[] shadowFlags;
    private final Map<UUID, LongAdder>[] players;

    @SuppressWarnings("unchecked")
    public CheckMetrics(int slots) {
        this.slots = Math.max(0, slots);
        this.flags = new LongAdder[this.slots];
        this.shadowFlags = new LongAdder[this.slots];
        this.players = new Map[this.slots];
        for (int i = 0; i < this.slots; i++) {
            flags[i] = new LongAdder();
            shadowFlags[i] = new LongAdder();
        }
    }

    /** Records one violation of {@code slot} for {@code player}. Safe from any thread. */
    public void record(int slot, UUID player) {
        record(slot, player, false);
    }

    /** Records one violation; {@code shadow} marks a flag that did not punish. Safe from any thread. */
    public void record(int slot, UUID player, boolean shadow) {
        if (slot < 0 || slot >= slots || player == null) {
            return;
        }
        flags[slot].increment();
        if (shadow) {
            shadowFlags[slot].increment();
        }
        Map<UUID, LongAdder> map = players[slot];
        if (map == null) {
            synchronized (this) {
                map = players[slot];
                if (map == null) {
                    map = new ConcurrentHashMap<>();
                    players[slot] = map;
                }
            }
        }
        LongAdder count = map.get(player);
        if (count == null) {
            if (map.size() >= MAX_PLAYERS) {
                return;
            }
            count = map.computeIfAbsent(player, ignored -> new LongAdder());
        }
        count.increment();
    }

    /** The false-positive view of one check, or {@code null} for an unknown slot. */
    public Detail detail(int slot, String checkId) {
        if (slot < 0 || slot >= slots) {
            return null;
        }
        Map<UUID, LongAdder> map = players[slot];
        int single = 0;
        int heavy = 0;
        List<Map.Entry<UUID, Long>> all = new ArrayList<>();
        if (map != null) {
            for (Map.Entry<UUID, LongAdder> entry : map.entrySet()) {
                long count = entry.getValue().sum();
                if (count == 1) {
                    single++;
                }
                if (count >= HEAVY_FLAGS) {
                    heavy++;
                }
                all.add(Map.entry(entry.getKey(), count));
            }
        }
        all.sort(Map.Entry.<UUID, Long>comparingByValue().reversed());
        return new Detail(checkId, flags[slot].sum(), shadowFlags[slot].sum(), all.size(), single, heavy,
                List.copyOf(all.subList(0, Math.min(TOP, all.size()))));
    }

    public long flags(int slot) {
        return slot < 0 || slot >= slots ? 0L : flags[slot].sum();
    }

    public int players(int slot) {
        if (slot < 0 || slot >= slots) {
            return 0;
        }
        Map<UUID, LongAdder> map = players[slot];
        return map == null ? 0 : map.size();
    }

    /** All checks with at least one flag, most flagged first. */
    public List<Entry> entries(CheckRegistry registry) {
        List<Entry> entries = new ArrayList<>();
        int count = Math.min(slots, registry.size());
        for (int slot = 0; slot < count; slot++) {
            long total = flags(slot);
            if (total > 0) {
                entries.add(new Entry(registry.descriptor(slot).id(), total, players(slot)));
            }
        }
        entries.sort(Comparator.comparingLong(Entry::flags).reversed());
        return List.copyOf(entries);
    }

    public void reset() {
        for (int i = 0; i < slots; i++) {
            flags[i].reset();
            shadowFlags[i].reset();
            Map<UUID, LongAdder> map = players[i];
            if (map != null) {
                map.clear();
            }
        }
    }

    @Override
    public String toString() {
        long total = 0L;
        for (int i = 0; i < slots; i++) {
            total += flags[i].sum();
        }
        return "CheckMetrics[slots=" + slots + ", flags=" + total + "]";
    }
}
