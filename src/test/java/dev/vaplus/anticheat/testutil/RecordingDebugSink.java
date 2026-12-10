package dev.vaplus.anticheat.testutil;

import dev.vaplus.anticheat.alert.DebugSink;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.player.PlayerData;

import java.util.ArrayList;
import java.util.List;

public final class RecordingDebugSink implements DebugSink {

    private final String checkId;
    private final List<String> lines = new ArrayList<>();

    public RecordingDebugSink(String checkId) {
        this.checkId = checkId;
    }

    @Override
    public boolean isWatching(PlayerData player, CheckDescriptor check) {
        return checkId.equals(check.id());
    }

    @Override
    public void send(PlayerData player, CheckDescriptor check, String message) {
        lines.add(message);
    }

    public boolean saw(String prefix) {
        return lines.stream().anyMatch(line -> line.startsWith(prefix));
    }
}
