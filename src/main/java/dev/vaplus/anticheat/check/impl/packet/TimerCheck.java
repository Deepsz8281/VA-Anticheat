package dev.vaplus.anticheat.check.impl.packet;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTickingState;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.latency.MarkerTracker;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.Locale;

/**
 * Timer: a client whose game clock runs faster than real time (game-speed hacks).
 *
 * <p>Additional signals (Grim equivalents in brackets):
 * <ul>
 *   <li>{@code tick-order} (TickTimer / VehicleTimer, 1.21.2+ clients): more than one movement
 *       packet, or more than one vehicle move, inside one client tick. Vanilla sends at most one of
 *       each per tick; the answer to a server teleport, a vehicle correction and the full position
 *       re-sync right before an item use are the only extra ones. Like {@code blink} and
 *       {@code post}, the count is judged at the tick end, so the pre-use re-sync can be taken
 *       back out after the {@code USE_ITEM} arrives.</li>
 *   <li>{@code negative} (NegativeTimer, 1.21.2+ clients): the client clock falls more than
 *       {@code negative-drift-millis} behind the time the client provably reached (its newest marker
 *       answer): it answers pings in real time but ticks slower. Experimental.</li>
 *   <li>{@code ping-abuse-limit-millis} (TimerLimit): while ticks keep arriving but marker answers
 *       do not, the proven client time is never taken as older than this, so withholding answers
 *       banks at most this much time. After a real stall (no packets at all for 500 ms) the limit
 *       waits for the next answer, so a lag burst stays lag.</li>
 * </ul>
 *
 * <p>The check keeps a <em>client clock</em>: every client tick advances it by one tick length
 * (50 ms at the vanilla rate). A tick cannot arrive before it happened, so for an honest client
 * that clock never overtakes the server's own clock; a client ticking faster than real time
 * inevitably does. Each tick that lands in the future counts once and is taken back out of the
 * clock, so the flag rate is proportional to the speed-up (1.1x = one excess tick in ten).
 *
 * <p>Lag is not a false positive: packets delayed by the network arrive late, never early, and the
 * burst that follows a stall only brings the clock back to the present. A client-side hitch (frame
 * freeze, GC, chunk loading) needs one more allowance: after the freeze vanilla
 * ({@code Minecraft#runTick}) first handles the queued packets, answering the newest marker, and
 * only then runs up to 10 owed catch-up ticks in one burst. Those ticks belong to the time before
 * that answer, so after a gap the lower bound below is lowered by the owed time
 * ({@code min(gap, 10 ticks)}), and the allowance shrinks by one tick length per counted tick. To keep a client from
 * <em>banking</em> time (standing still or holding packets, then spending the saved ticks in one
 * burst), the clock is pulled up to the send time of the newest marker the client acknowledged,
 * minus {@code clock-drift-millis}: the client provably existed at that instant. What remains is
 * the bank a client gets by withholding the acknowledgements themselves, which is indistinguishable
 * from a connection stall and bounded by {@code latency.ack-timeout}.
 *
 * <p>Tick sources: 1.21.2+ clients send an explicit tick-end packet. Older clients are counted by
 * movement packet; their teleport answers and the duplicated position+look packet sent before an
 * item use are not ticks and are skipped. A server-side {@code /tick rate} is followed from the
 * outbound ticking-state packet: a faster rate applies at once, a slower one only after the client
 * acknowledged it.
 */
public final class TimerCheck extends Check implements ClientTickCheck, OutboundPacketCheck, PacketCheck {

    public static final double DEFAULT_CLOCK_DRIFT_MILLIS = 120.0;
    public static final float VANILLA_TICK_RATE = 20.0F;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long VANILLA_TICK_NANOS = NANOS_PER_SECOND / 20L;
    /** Client ticks the clock waits for a first latency sample before anchoring without one. */
    static final int MAX_UNANCHORED_TICKS = 40;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("timer", CheckCategory.PACKET)
            .displayName("Timer")
            .description("Client ticks faster than real time")
            .defaults(CheckDefaults.of(CheckCategory.PACKET)
                    .withBufferLimit(3.0)
                    .withBufferDecay(0.01)
                    .withBufferMax(8.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE)
            .build();

    private long driftNanos = (long) (DEFAULT_CLOCK_DRIFT_MILLIS * NANOS_PER_MILLI);
    public static final long DEFAULT_NEGATIVE_DRIFT_MILLIS = 1200L;
    public static final long DEFAULT_PING_ABUSE_LIMIT_MILLIS = 1000L;
    private boolean checkTickOrder = true;
    private boolean checkNegative = true;
    private long negativeDriftNanos = DEFAULT_NEGATIVE_DRIFT_MILLIS * NANOS_PER_MILLI;
    /** Negative = no limit. */
    private long pingAbuseLimitNanos = DEFAULT_PING_ABUSE_LIMIT_MILLIS * NANOS_PER_MILLI;
    private int movementPacketsThisTick;
    private int vehicleMovesThisTick;
    private boolean teleportAnswerPending;
    /** The last movement packet carried position and rotation (the pre-use re-sync shape). */
    private boolean lastMovementFull;
    private int unconfirmedTeleports;
    private int vehicleCorrections;
    /** Ticks further apart than this are a stall (lag), not withheld marker answers. */
    static final long STALL_GAP_NANOS = 500L * 1_000_000L;
    private long lastTickWallNanos;
    /** Proven client time at the last stall; the limit is off until a newer answer arrives. */
    private long stallProvenTime = Long.MIN_VALUE;
    /** Clock of the negative signal: never pulled up, so a slow client falls behind it. 0 = unset. */
    private long negativeClock;

    /** Estimated client time in the server's {@code nanoTime} domain; 0 = not anchored. */
    private long clock;
    private long tickNanos = VANILLA_TICK_NANOS;
    private int rateEpoch;
    private int unanchoredTicks;
    /** Excess ticks since the last violation (details only). */
    private int excessTicks;
    /** Vanilla's client catch-up limit: ticks run in one frame after a hitch. */
    static final int MAX_CATCH_UP_TICKS = 10;
    /** Catch-up time the client may still owe after a gap; lowers the marker floor, see class doc. */
    private long owedNanos;

    public TimerCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        double drift = options.getDouble("clock-drift-millis", DEFAULT_CLOCK_DRIFT_MILLIS);
        if (!Double.isFinite(drift) || drift < 0.0 || drift > 5000.0) {
            drift = DEFAULT_CLOCK_DRIFT_MILLIS;
        }
        driftNanos = (long) (drift * NANOS_PER_MILLI);
        checkTickOrder = options.getBoolean("check-tick-order", true);
        checkNegative = options.getBoolean("check-negative", true);
        long negative = options.getInt("negative-drift-millis", (int) DEFAULT_NEGATIVE_DRIFT_MILLIS);
        negativeDriftNanos = (negative >= 200L && negative <= 30_000L ? negative : DEFAULT_NEGATIVE_DRIFT_MILLIS)
                * NANOS_PER_MILLI;
        long limit = options.getInt("ping-abuse-limit-millis", (int) DEFAULT_PING_ABUSE_LIMIT_MILLIS);
        pingAbuseLimitNanos = limit < 0 ? -1L : Math.max(200L, Math.min(60_000L, limit)) * NANOS_PER_MILLI;
    }

    // ------------------------------------------------------------------ tick order

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.PLAYER_FLYING || type == PacketType.Play.Client.PLAYER_POSITION
                || type == PacketType.Play.Client.PLAYER_ROTATION
                || type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
            onMovementPacket(type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION);
        } else if (type == PacketType.Play.Client.VEHICLE_MOVE) {
            onVehicleMove();
        } else if (type == PacketType.Play.Client.TELEPORT_CONFIRM) {
            onTeleportConfirm();
        } else if (type == PacketType.Play.Client.USE_ITEM) {
            onUseItem();
        }
    }

    /** The client confirmed a server teleport; its position+look answer follows at once. */
    void onTeleportConfirm() {
        // only for a teleport the server really sent: a fake confirm used to buy an extra move
        if (unconfirmedTeleports > 0) {
            unconfirmedTeleports--;
            teleportAnswerPending = true;
        }
    }

    /** The server teleported the client; its confirm and position answer follow later. */
    void onServerTeleport() {
        unconfirmedTeleports = Math.min(8, unconfirmedTeleports + 1);
    }

    /** The server corrected the vehicle; the client answers with an extra vehicle move. */
    void onServerVehicleCorrection() {
        vehicleCorrections = Math.min(2, vehicleCorrections + 1);
    }

    /** A movement packet (tick-order). */
    void onMovementPacket() {
        onMovementPacket(false);
    }

    /**
     * A movement packet; {@code full} when it carries position and rotation. The count is judged at
     * the tick end, see {@link #judgeTickOrder()}.
     */
    void onMovementPacket(boolean full) {
        if (teleportAnswerPending) {
            // the position+look answering a server teleport is sent while handling that packet
            teleportAnswerPending = false;
            return;
        }
        movementPacketsThisTick++;
        lastMovementFull = full;
    }

    /**
     * The full position packet right before an item use is vanilla's pre-use re-sync
     * ({@code MultiPlayerGameMode#useItem}), not a second tick of movement: it is taken back out of
     * this tick's count so a normal item use on a 1.21.2+ client is not read as a timer.
     */
    void onUseItem() {
        if (lastMovementFull && movementPacketsThisTick > 0) {
            movementPacketsThisTick--;
        }
        lastMovementFull = false;
    }

    /** A client vehicle move (tick-order, Grim's VehicleTimer). */
    void onVehicleMove() {
        if (vehicleCorrections > 0) {
            // the client answers a server vehicle correction at once
            vehicleCorrections--;
            return;
        }
        vehicleMovesThisTick++;
    }

    /** Judges the packets of the tick that just ended (all vanilla allowances already applied). */
    private void judgeTickOrder() {
        if (!checkTickOrder || !player.tickEndMode()) {
            return;
        }
        if (movementPacketsThisTick > 1) {
            tickOrderViolation("movement packets=" + movementPacketsThisTick);
        }
        if (vehicleMovesThisTick > 1) {
            tickOrderViolation("vehicle moves=" + vehicleMovesThisTick);
        }
    }

    private void tickOrderViolation(String what) {
        if (isExempt()) {
            return;
        }
        // deterministic: no buffer
        violation("tick-order " + what + " in one client tick");
    }

    @Override
    protected void onReset() {
        clock = 0L;
        unanchoredTicks = 0;
        excessTicks = 0;
        owedNanos = 0L;
        lastMovementFull = false;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.VEHICLE_MOVE) {
            onServerVehicleCorrection();
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.PLAYER_POSITION_AND_LOOK) {
            onServerTeleport();
            return;
        }
        if (event.getPacketType() != PacketType.Play.Server.TICKING_STATE) {
            return;
        }
        applyTickRate(new WrapperPlayServerTickingState(event).getTickRate());
    }

    /**
     * Follows a server tick-rate change (owner thread). Until the client acknowledged the change it
     * may tick at either rate, so the shorter tick length (the one that advances the clock less)
     * stays in effect during that window.
     */
    void applyTickRate(float ticksPerSecond) {
        float rate = Float.isFinite(ticksPerSecond) ? Math.max(1.0F, Math.min(10_000.0F, ticksPerSecond))
                : VANILLA_TICK_RATE;
        long next = Math.max(1L, (long) (NANOS_PER_SECOND / (double) rate));
        int epoch = ++rateEpoch;
        if (next <= tickNanos) {
            tickNanos = next;
            return;
        }
        MarkerTracker acks = player.acks();
        acks.whenAcked(acks.sendMarker(), () -> {
            if (epoch == rateEpoch) {
                tickNanos = next;
            }
        });
    }

    /** Tick length currently assumed for this client (tests, diagnostics). */
    long tickNanos() {
        return tickNanos;
    }

    @Override
    public void onClientTick() {
        judgeTickOrder();
        movementPacketsThisTick = 0;
        vehicleMovesThisTick = 0;
        lastMovementFull = false;
        long now = player.context().time().nanoTime();
        if (isExempt()) {
            clock = 0L;
            return;
        }
        if (!player.tickEndMode() && !countsAsTick(player.movementUpdate())) {
            return;
        }
        MarkerTracker acks = player.acks();
        if (clock == 0L) {
            // Anchor behind the present: this packet left the client about half a round trip ago.
            // Without a latency sample the anchor would sit too far ahead for a high-ping client
            // (and flag once its latency improves), so wait briefly for the first acknowledgement.
            long rtt = acks.smoothedRttMillis();
            if (rtt < 0 && unanchoredTicks++ < MAX_UNANCHORED_TICKS) {
                return;
            }
            unanchoredTicks = 0;
            clock = now - driftNanos - (rtt > 0 ? rtt * NANOS_PER_MILLI / 2 : 0L);
            owedNanos = 0L;
            return;
        }
        clock += tickNanos;
        long provenClientTime = acks.lastAckedSentAtNanos();
        long gap = lastTickWallNanos != 0L ? now - lastTickWallNanos : 0L;
        if (gap > STALL_GAP_NANOS) {
            stallProvenTime = provenClientTime;
            negativeClock = 0L;
        } else if (gap >= (MAX_CATCH_UP_TICKS * tickNanos * 4) / 5) {
            // a hitch near vanilla's catch-up limit: the network may have shortened the visible gap
            negativeClock = 0L;
        }
        if (gap > tickNanos) {
            // the ticks after a gap may be vanilla catch-up ticks owed from before the marker answer
            owedNanos = Math.max(owedNanos, Math.min(MAX_CATCH_UP_TICKS * tickNanos, gap));
        }
        lastTickWallNanos = now;
        negative(now, provenClientTime);
        if (pingAbuseLimitNanos > 0L && provenClientTime != 0L && provenClientTime != stallProvenTime
                && now - provenClientTime > pingAbuseLimitNanos) {
            // ticks keep coming while marker answers do not: bank at most the limit
            provenClientTime = now - pingAbuseLimitNanos;
        }
        if (provenClientTime != 0L && clock < provenClientTime - driftNanos - owedNanos) {
            clock = provenClientTime - driftNanos - owedNanos;
        }
        // each counted tick pays back one tick of the catch-up allowance: the floor rises with the burst
        owedNanos = Math.max(0L, owedNanos - tickNanos);
        if (clock - now > 0L) {
            long ahead = clock - now;
            // Take the tick back out: the next flag needs a further tick of real speed-up.
            clock -= tickNanos;
            excessTicks++;
            if (raiseBuffer(1.0)) {
                violation("ahead=" + String.format(Locale.ROOT, "%.1f", ahead / (double) NANOS_PER_MILLI) + "ms"
                        + " excess-ticks=" + excessTicks
                        + " tick=" + String.format(Locale.ROOT, "%.1f", tickNanos / (double) NANOS_PER_MILLI) + "ms"
                        + " rtt=" + acks.smoothedRttMillis() + "ms");
                resetBuffer();
                excessTicks = 0;
            }
        } else {
            lowerBuffer();
        }
        if (debugging() && player.clientTicks() % 20 == 0) {
            debug("behind=" + (now - clock) / NANOS_PER_MILLI + "ms tick=" + tickNanos / NANOS_PER_MILLI
                    + "ms buffer=" + String.format(Locale.ROOT, "%.2f", buffer()));
        }
    }

    /**
     * Negative timer: a separate clock that advances one tick length per tick and is never pulled up.
     * When it falls more than the drift behind the time the client provably reached, the client
     * ticks slower than real time while answering markers. The clock restarts after every flag and
     * after a stall (no ticks for 500 ms), so the flag rate follows the slowdown.
     */
    private void negative(long now, long provenClientTime) {
        if (!checkNegative || !player.tickEndMode() || provenClientTime == 0L) {
            negativeClock = 0L;
            return;
        }
        if (negativeClock == 0L) {
            negativeClock = provenClientTime - driftNanos;
            return;
        }
        negativeClock += tickNanos;
        if (negativeClock > now) {
            negativeClock = now;
        }
        if (negativeClock < provenClientTime - negativeDriftNanos) {
            long behind = provenClientTime - negativeClock;
            negativeClock = provenClientTime - driftNanos;
            if (raiseBuffer(1.5)) {
                violation("negative behind=" + behind / NANOS_PER_MILLI + "ms (ticks slower than real time)");
                resetBuffer();
            }
        }
    }

    /**
     * Pre-1.21.2 clients have no tick-end packet; a movement packet stands for a tick unless it is
     * a teleport answer or the duplicated position+look packet (identical position) that 1.17+
     * clients send before using an item.
     */
    private static boolean countsAsTick(MovementUpdate update) {
        if (update.teleport()) {
            return false;
        }
        return !(update.positionChanged() && update.rotationChanged()
                && update.deltaX() == 0.0 && update.deltaY() == 0.0 && update.deltaZ() == 0.0);
    }
}
