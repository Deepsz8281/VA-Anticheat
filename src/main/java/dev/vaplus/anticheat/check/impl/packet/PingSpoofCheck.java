package dev.vaplus.anticheat.check.impl.packet;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientKeepAlive;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerKeepAlive;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

/**
 * PingSpoof: the round trip of the server's keep-alive and the round trip of this plugin's ping
 * markers disagree. Both are answered by the same client over the same connection, so they measure
 * the same latency (the marker answer can trail by about one frame, because vanilla answers pings on
 * the main thread).
 *
 * <ul>
 *   <li>{@code keepalive}: keep-alive answered much later than the markers. FakePing / PingSpoof
 *       modules hold back keep-alive answers to show a high ping (and to make other plugins'
 *       lag compensation lenient).</li>
 *   <li>{@code transaction}: markers answered much later than the keep-alive. Disablers and
 *       backtrack-style modules hold back the markers (transactions) but not the keep-alive.</li>
 * </ul>
 * "Much later" is above {@code max(min-difference-millis, ratio x the smaller round trip)}; a signal
 * needs {@code min-samples} keep-alives in a row (vanilla servers send one every 15 seconds).
 *
 * <p>Window freeze: while a 1.19.4+ client's main thread sits in {@code pollEvents} for more than
 * 200 ms (the player drags or resizes the window), vanilla holds the keep-alive answer back and sends
 * it at the start of the next client tick. The longest gap between client ticks while a keep-alive
 * was pending is therefore taken off its round trip before comparing (only gaps of at least
 * {@link #FREEZE_MIN_NANOS}). A fake-ping module holds the answer while the client keeps ticking, so
 * it gets no allowance. (Idea from Grim's public PacketOrderP fix #3056; no Grim code used.)
 */
public final class PingSpoofCheck extends Check implements PacketCheck, OutboundPacketCheck, ClientTickCheck {

    public static final long DEFAULT_MIN_DIFFERENCE_MILLIS = 250L;
    public static final double DEFAULT_RATIO = 1.0;
    public static final int DEFAULT_MIN_SAMPLES = 2;
    private static final int PENDING = 8;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    /** Vanilla only defers keep-alive answers once the main thread was frozen this long. */
    static final long FREEZE_MIN_NANOS = 200L * NANOS_PER_MILLI;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("pingspoof", CheckCategory.PACKET)
            .displayName("PingSpoof")
            .description("Keep-alive and ping-marker round trips disagree (fake ping, held transactions)")
            .defaults(CheckDefaults.of(CheckCategory.PACKET)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.25)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE)
            .build();

    private long minDifferenceMillis = DEFAULT_MIN_DIFFERENCE_MILLIS;
    private double ratio = DEFAULT_RATIO;
    private int minSamples = DEFAULT_MIN_SAMPLES;

    private final long[] pendingIds = new long[PENDING];
    private final long[] pendingSentAt = new long[PENDING];
    /** Longest client tick gap (window freeze) seen while each keep-alive was pending. */
    private final long[] pendingFreeze = new long[PENDING];
    /** Wall time of the last client tick; 0 = none yet. */
    private long lastTickNanos;
    private int pendingNext;
    private int pendingSize;
    private int keepAliveRun;
    private int transactionRun;

    public PingSpoofCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int difference = options.getInt("min-difference-millis", (int) DEFAULT_MIN_DIFFERENCE_MILLIS);
        minDifferenceMillis = difference >= 50 && difference <= 10_000 ? difference : DEFAULT_MIN_DIFFERENCE_MILLIS;
        double r = options.getDouble("ratio", DEFAULT_RATIO);
        ratio = Double.isFinite(r) && r >= 0.0 && r <= 20.0 ? r : DEFAULT_RATIO;
        int samples = options.getInt("min-samples", DEFAULT_MIN_SAMPLES);
        minSamples = samples >= 1 && samples <= 20 ? samples : DEFAULT_MIN_SAMPLES;
    }

    @Override
    protected void onReset() {
        keepAliveRun = 0;
        transactionRun = 0;
    }

    @Override
    public void onClientTick() {
        onClientTickAt(player.context().time().nanoTime());
    }

    /** Primitive entry point (tests): a client tick at {@code nowNanos}. */
    void onClientTickAt(long nowNanos) {
        if (lastTickNanos != 0L) {
            recordFreeze(nowNanos);
        }
        lastTickNanos = nowNanos;
    }

    /** Credits the tick gap ending at {@code nowNanos} to every keep-alive pending during it. */
    private void recordFreeze(long nowNanos) {
        long gap = nowNanos - lastTickNanos;
        if (gap < FREEZE_MIN_NANOS) {
            return;
        }
        for (int i = 0; i < pendingSize; i++) {
            if (pendingIds[i] == Long.MIN_VALUE || pendingSentAt[i] >= nowNanos) {
                continue;
            }
            long overlap = Math.min(gap, nowNanos - pendingSentAt[i]);
            pendingFreeze[i] = Math.max(pendingFreeze[i], overlap);
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.KEEP_ALIVE) {
            onKeepAliveSent(new WrapperPlayServerKeepAlive(event).getId(), player.context().time().nanoTime());
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.KEEP_ALIVE) {
            onKeepAliveAnswer(new WrapperPlayClientKeepAlive(event).getId(), player.context().time().nanoTime(),
                    player.acks().smoothedRttMillis());
        }
    }

    /** Primitive entry point (tests). */
    void onKeepAliveSent(long id, long nowNanos) {
        pendingIds[pendingNext] = id;
        pendingSentAt[pendingNext] = nowNanos;
        pendingFreeze[pendingNext] = 0L;
        pendingNext = (pendingNext + 1) % PENDING;
        pendingSize = Math.min(PENDING, pendingSize + 1);
    }

    /** Primitive entry point (tests): a keep-alive answer and the current marker round trip. */
    void onKeepAliveAnswer(long id, long nowNanos, long markerRttMillis) {
        long sentAt = Long.MIN_VALUE;
        long freeze = 0L;
        if (lastTickNanos != 0L) {
            // a freeze still running when the answer arrives (the answer leads the next tick packet)
            recordFreeze(nowNanos);
        }
        for (int i = 0; i < pendingSize; i++) {
            if (pendingIds[i] == id) {
                sentAt = pendingSentAt[i];
                freeze = pendingFreeze[i];
                pendingIds[i] = Long.MIN_VALUE;
                break;
            }
        }
        if (sentAt == Long.MIN_VALUE || markerRttMillis < 0 || isExempt()) {
            // unknown ids are BadPackets' business; no marker sample yet means nothing to compare
            return;
        }
        long keepAliveRtt = Math.max(0L, (nowNanos - sentAt) / NANOS_PER_MILLI);
        // the part of the round trip vanilla itself held the answer back (window freeze)
        long heldRtt = Math.max(0L, (nowNanos - sentAt - freeze) / NANOS_PER_MILLI);
        long smaller = Math.min(keepAliveRtt, markerRttMillis);
        long allowed = Math.max(minDifferenceMillis, Math.round(smaller * ratio));
        if (heldRtt - markerRttMillis > allowed) {
            transactionRun = 0;
            if (++keepAliveRun >= minSamples) {
                keepAliveRun = 0;
                flag("keepalive answered after " + keepAliveRtt + " ms, ping markers after " + markerRttMillis + " ms");
            }
        } else if (markerRttMillis - keepAliveRtt > allowed) {
            keepAliveRun = 0;
            if (++transactionRun >= minSamples) {
                transactionRun = 0;
                flag("transaction ping markers answered after " + markerRttMillis + " ms, keepalive after "
                        + keepAliveRtt + " ms");
            }
        } else {
            keepAliveRun = 0;
            transactionRun = 0;
            lowerBuffer();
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
