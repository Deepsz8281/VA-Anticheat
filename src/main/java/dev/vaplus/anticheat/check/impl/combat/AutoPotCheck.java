package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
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
 * AutoPot / AutoSoup-style silent throws: the pitch snaps down to the feet in one packet, an item is
 * used, and within a few packets the pitch snaps back to where it was. The camera never moved; only
 * the sent rotation did. Humans who look down to throw a splash potion or a wind charge turn over
 * several ticks and do not land back on their exact start pitch.
 *
 * <p>Signal: at an item use ({@code USE_ITEM}), the latest rotation has pitch at least
 * {@code min-down-pitch} and the rotation sent before it was at least {@code min-snap-degrees} higher;
 * then within {@code return-packets} rotation packets the first large move back (at least half the
 * snap) lands within {@code return-degrees} of that earlier pitch. A rough flick back followed by a
 * correction is no sample. Experimental.
 */
public final class AutoPotCheck extends Check implements PacketCheck {

    public static final float DEFAULT_MIN_DOWN_PITCH = 70.0f;
    public static final float DEFAULT_MIN_SNAP_DEGREES = 40.0f;
    public static final int DEFAULT_RETURN_PACKETS = 3;
    /** Silent modules restore the exact rotation; a human flick back lands within 1 degree only by chance. */
    public static final float DEFAULT_RETURN_DEGREES = 1.0f;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("autopot", CheckCategory.COMBAT)
            .displayName("AutoPot")
            .description("Silent look-down throws (auto potion, auto soup, silent wind charges)")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(6.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.VEHICLE)
            .build();

    private float minDownPitch = DEFAULT_MIN_DOWN_PITCH;
    private float minSnapDegrees = DEFAULT_MIN_SNAP_DEGREES;
    private int returnPackets = DEFAULT_RETURN_PACKETS;
    private float returnDegrees = DEFAULT_RETURN_DEGREES;

    private boolean havePitch;
    private float pitch;
    private float previousPitch;
    private boolean waiting;
    private float startPitch;
    private float snapPitch;
    private int waited;

    public AutoPotCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        minDownPitch = (float) clamp(options.getDouble("min-down-pitch", DEFAULT_MIN_DOWN_PITCH), 30.0, 90.0);
        minSnapDegrees = (float) clamp(options.getDouble("min-snap-degrees", DEFAULT_MIN_SNAP_DEGREES), 10.0, 180.0);
        int packets = options.getInt("return-packets", DEFAULT_RETURN_PACKETS);
        returnPackets = packets >= 1 && packets <= 20 ? packets : DEFAULT_RETURN_PACKETS;
        returnDegrees = (float) clamp(options.getDouble("return-degrees", DEFAULT_RETURN_DEGREES), 0.0, 30.0);
    }

    private static double clamp(double value, double min, double max) {
        return Double.isFinite(value) ? Math.max(min, Math.min(max, value)) : min;
    }

    @Override
    protected void onReset() {
        waiting = false;
        havePitch = false;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (WrapperPlayClientPlayerFlying.isFlying(type)) {
            WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
            if (packet.hasRotationChanged()) {
                onPitch(packet.getLocation().getPitch());
            }
        } else if (type == PacketType.Play.Client.USE_ITEM) {
            onUse();
        }
    }

    /** Primitive entry point (tests): a sent pitch. */
    void onPitch(float value) {
        if (!Float.isFinite(value)) {
            return;
        }
        previousPitch = havePitch ? pitch : value;
        pitch = value;
        havePitch = true;
        if (!waiting) {
            return;
        }
        // Only the first large move back is judged: a silent module jumps straight back to the old
        // pitch, a human who lands roughly and corrects afterwards is not a sample.
        if (Math.abs(value - snapPitch) >= minSnapDegrees * 0.5) {
            waiting = false;
            if (Math.abs(value - startPitch) <= returnDegrees) {
                flag(String.format(Locale.ROOT, "pitch %.1f -> %.1f, used an item, back to %.1f within %d packets",
                        startPitch, snapPitch, value, waited + 1));
            } else {
                lowerBuffer();
            }
            return;
        }
        if (++waited >= returnPackets) {
            waiting = false;
            lowerBuffer();
        }
    }

    /** Primitive entry point (tests): an item use. */
    void onUse() {
        if (!havePitch || waiting || isExempt()) {
            return;
        }
        if (pitch >= minDownPitch && pitch - previousPitch >= minSnapDegrees) {
            waiting = true;
            startPitch = previousPitch;
            snapPitch = pitch;
            waited = 0;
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
