package dev.vaplus.anticheat.check.impl.packet;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientTeleportConfirm;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerPositionAndLook;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.Locale;

/**
 * NoRotate: ignoring the rotation of a server teleport.
 *
 * <p>Vanilla ({@code ClientPacketListener.handleMovePlayer}) applies the teleport's position and
 * rotation, then answers with {@code TELEPORT_CONFIRM} followed by a full position-and-rotation
 * packet that carries exactly the rotation it applied. For a teleport with absolute yaw and pitch that
 * is the server's rotation (pitch clamped to +-90). NoRotate modules keep the camera where it was, so
 * the answer carries the old rotation. Only absolute rotations are judged (relative flags would need
 * the client's rotation at the moment it handled the packet). Yaw is compared modulo 360.
 */
public final class NoRotateCheck extends Check implements PacketCheck, OutboundPacketCheck {

    public static final double DEFAULT_TOLERANCE = 0.01;
    private static final int PENDING = 16;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("norotate", CheckCategory.PACKET)
            .displayName("NoRotate")
            .description("Ignoring the rotation of a server teleport")
            .defaults(CheckDefaults.of(CheckCategory.PACKET)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(4.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.VEHICLE)
            .build();

    private double tolerance = DEFAULT_TOLERANCE;

    private final int[] ids = new int[PENDING];
    private final float[] yaws = new float[PENDING];
    private final float[] pitches = new float[PENDING];
    private int next;
    private int size;
    private boolean expecting;
    private float expectedYaw;
    private float expectedPitch;

    public NoRotateCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        double value = options.getDouble("tolerance", DEFAULT_TOLERANCE);
        tolerance = Double.isFinite(value) && value >= 0.0 && value <= 10.0 ? value : DEFAULT_TOLERANCE;
    }

    @Override
    protected void onReset() {
        expecting = false;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.PLAYER_POSITION_AND_LOOK) {
            WrapperPlayServerPlayerPositionAndLook packet = new WrapperPlayServerPlayerPositionAndLook(event);
            boolean absolute = !packet.isRelativeFlag(RelativeFlag.YAW) && !packet.isRelativeFlag(RelativeFlag.PITCH);
            onTeleportSent(packet.getTeleportId(), absolute, packet.getYaw(), packet.getPitch());
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.TELEPORT_CONFIRM) {
            onConfirm(new WrapperPlayClientTeleportConfirm(event).getTeleportId());
        } else if (expecting && WrapperPlayClientPlayerFlying.isFlying(type)) {
            WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
            if (packet.hasRotationChanged()) {
                Location location = packet.getLocation();
                onAnswer(location.getYaw(), location.getPitch());
            } else {
                expecting = false;
            }
        }
    }

    /** Primitive entry point (tests). Relative rotations are remembered as "not judged". */
    void onTeleportSent(int teleportId, boolean absoluteRotation, float yaw, float pitch) {
        ids[next] = teleportId;
        yaws[next] = absoluteRotation ? yaw : Float.NaN;
        pitches[next] = Math.max(-90.0f, Math.min(90.0f, pitch));
        next = (next + 1) % PENDING;
        size = Math.min(PENDING, size + 1);
    }

    /** Primitive entry point (tests): the client confirmed a teleport. */
    void onConfirm(int teleportId) {
        expecting = false;
        for (int i = 0; i < size; i++) {
            if (ids[i] == teleportId && !Float.isNaN(yaws[i])) {
                expecting = true;
                expectedYaw = yaws[i];
                expectedPitch = pitches[i];
                yaws[i] = Float.NaN;
                return;
            }
        }
    }

    /** Primitive entry point (tests): the rotation of the movement packet after the confirm. */
    void onAnswer(float yaw, float pitch) {
        expecting = false;
        // Riding: the client keeps following the vehicle's rotation rules, not judged.
        if (isExempt() || player.vehicle().inVehicle()) {
            return;
        }
        // vanilla may store the yaw modulo 360 (absRotateTo), so compare the wrapped difference
        double yawError = Math.abs(((yaw - expectedYaw) % 360.0 + 540.0) % 360.0 - 180.0);
        double pitchError = Math.abs(pitch - expectedPitch);
        if (yawError <= tolerance && pitchError <= tolerance) {
            lowerBuffer();
            return;
        }
        String details = String.format(Locale.ROOT, "answered teleport with yaw=%.2f pitch=%.2f, server sent yaw=%.2f pitch=%.2f",
                yaw, pitch, expectedYaw, expectedPitch);
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }
}
