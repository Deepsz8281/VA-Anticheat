package dev.vaplus.anticheat.diagnostics;

import java.util.List;
import java.util.UUID;

/** One local research sample, without account identifiers, target IDs, or absolute coordinates. */
public record RotationTrace(UUID session, int protocol, long tick, Status status, double yawMiss,
                            CenterLook centerLook, List<Look> looks) {

    public static final int SIDE_TICKS = 3;

    public enum Status { COMPLETE, NO_TICK_END, TIMING_GAP, MULTIPLE_LOOKS, MULTIPLE_ATTACKS, TARGET_SWITCH, UNSAFE_LOOK }

    public enum CenterLook { NONE, BEFORE_ATTACK, AFTER_ATTACK }

    public record Look(int tickOffset, float deltaYaw, float deltaPitch) {
    }

    public RotationTrace {
        looks = List.copyOf(looks);
    }

    String json() {
        StringBuilder line = new StringBuilder(384)
                .append("{\"kind\":\"killaura-rotation\",\"schemaVersion\":1,\"session\":\"").append(session)
                .append("\",\"protocol\":").append(protocol).append(",\"tick\":").append(tick)
                .append(",\"status\":\"").append(status).append("\",\"yawMiss\":").append(yawMiss)
                .append(",\"centerLook\":\"").append(centerLook).append("\",\"looks\":[");
        for (int i = 0; i < looks.size(); i++) {
            if (i != 0) {
                line.append(',');
            }
            Look look = looks.get(i);
            line.append('[').append(look.tickOffset()).append(',').append(look.deltaYaw()).append(',')
                    .append(look.deltaPitch()).append(']');
        }
        return line.append("]}").toString();
    }
}
