package dev.vaplus.anticheat.diagnostics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Reader for {@link ReplayRecorder} files. Tolerant by design: blank lines, {@code #} comments and
 * malformed lines are skipped, so a recording cut off mid-line still replays everything before it.
 */
public final class ReplayFile {

    private ReplayFile() {
    }

    /** An attack line ({@code A}). */
    public record Attack(long millis, int entityId) {
    }

    /**
     * A block line: {@code B} (client interaction; {@code detail} is the face) or {@code W} (server
     * block change; {@code detail} is the global state id).
     */
    public record BlockEvent(char type, long millis, String kind, int x, int y, int z, String detail) {
    }

    /** Attack lines of a recording, in file order; malformed lines are skipped. */
    public static List<Attack> attacks(List<String> lines) {
        List<Attack> attacks = new ArrayList<>();
        for (String raw : lines) {
            String[] parts = raw == null ? null : raw.trim().split(",");
            if (parts == null || parts.length != 3 || !parts[0].equals("A")) {
                continue;
            }
            try {
                attacks.add(new Attack(Long.parseLong(parts[1]), Integer.parseInt(parts[2])));
            } catch (NumberFormatException ignored) {
                // tolerant reader
            }
        }
        return List.copyOf(attacks);
    }

    /** Block interaction ({@code B}) and server block change ({@code W}) lines, in file order. */
    public static List<BlockEvent> blockEvents(List<String> lines) {
        List<BlockEvent> events = new ArrayList<>();
        for (String raw : lines) {
            String[] parts = raw == null ? null : raw.trim().split(",");
            if (parts == null) {
                continue;
            }
            try {
                if (parts.length == 7 && parts[0].equals("B")) {
                    events.add(new BlockEvent('B', Long.parseLong(parts[1]), parts[2], Integer.parseInt(parts[3]),
                            Integer.parseInt(parts[4]), Integer.parseInt(parts[5]), parts[6]));
                } else if (parts.length == 6 && parts[0].equals("W")) {
                    events.add(new BlockEvent('W', Long.parseLong(parts[1]), "SET", Integer.parseInt(parts[2]),
                            Integer.parseInt(parts[3]), Integer.parseInt(parts[4]), parts[5]));
                }
            } catch (NumberFormatException ignored) {
                // tolerant reader
            }
        }
        return List.copyOf(events);
    }

    public static List<ReplayFrame> read(Path path) throws IOException {
        return parse(Files.readAllLines(path, StandardCharsets.UTF_8));
    }

    static List<ReplayFrame> parse(List<String> lines) {
        List<ReplayFrame> frames = new ArrayList<>(lines.size());
        for (String line : lines) {
            ReplayFrame frame = parseLine(line);
            if (frame != null) {
                frames.add(frame);
            }
        }
        return List.copyOf(frames);
    }

    private static ReplayFrame parseLine(String raw) {
        if (raw == null) {
            return null;
        }
        String line = raw.trim();
        if (line.isEmpty() || line.startsWith("#")) {
            return null;
        }
        String[] parts = line.split(",");
        if (parts.length != 8 || !parts[0].equals("M")) {
            return null;
        }
        try {
            long nanos = Long.parseLong(parts[1]);
            double x = Double.parseDouble(parts[2]);
            double y = Double.parseDouble(parts[3]);
            double z = Double.parseDouble(parts[4]);
            float yaw = Float.parseFloat(parts[5]);
            float pitch = Float.parseFloat(parts[6]);
            boolean onGround = Integer.parseInt(parts[7]) != 0;
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch) || nanos < 0L) {
                return null;
            }
            return new ReplayFrame(nanos, x, y, z, yaw, pitch, onGround);
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}
