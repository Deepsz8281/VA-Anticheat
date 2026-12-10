package dev.vaplus.anticheat.diagnostics;

import dev.vaplus.anticheat.diagnostics.RotationTrace.CenterLook;
import dev.vaplus.anticheat.diagnostics.RotationTrace.Status;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RotationTraceLogTest {

    @TempDir Path temp;

    @Test
    void doesNotCreateAFileOrDirectoryWithoutCaptures() {
        Path dir = temp.resolve("capture");
        new RotationTraceLog(dir, TestContexts.empty().logger).close();
        assertFalse(Files.exists(dir));
    }

    @Test
    void writesOneLocalFilePerSessionAndDrainsOnClose() throws IOException {
        Path dir = temp.resolve("capture");
        UUID one = UUID.randomUUID(), two = UUID.randomUUID();
        RotationTrace sample = new RotationTrace(one, 770, 40, Status.COMPLETE, 0.05,
                CenterLook.AFTER_ATTACK, List.of(new RotationTrace.Look(0, -3.25f, 1.75f)));
        RotationTrace diagnostic = new RotationTrace(one, 770, 44, Status.TIMING_GAP, 0.0, CenterLook.NONE, List.of());
        RotationTrace next = new RotationTrace(two, 770, 100, Status.COMPLETE, 0.0, CenterLook.NONE, List.of());
        try (RotationTraceLog log = new RotationTraceLog(dir, TestContexts.empty().logger)) {
            log.accept(sample);
            log.accept(next);
            log.accept(diagnostic);
        }
        String expected = "{\"kind\":\"killaura-rotation\",\"schemaVersion\":1,\"session\":\"" + one
                + "\",\"protocol\":770,\"tick\":40,\"status\":\"COMPLETE\",\"yawMiss\":0.05,"
                + "\"centerLook\":\"AFTER_ATTACK\",\"looks\":[[0,-3.25,1.75]]}";
        assertEquals(List.of(expected, diagnostic.json()), Files.readAllLines(dir.resolve(one + ".jsonl")));
        assertEquals(List.of(next.json()), Files.readAllLines(dir.resolve(two + ".jsonl")));
    }

    @Test
    void ioFailureStopsCaptureWithoutThrowingOrChangingTheExistingFile() throws IOException {
        Path blocked = Files.writeString(temp.resolve("not-a-directory"), "existing");
        var harness = TestContexts.empty();
        try (RotationTraceLog log = new RotationTraceLog(blocked, harness.logger)) {
            for (int i = 0; i < 3; i++) {
                log.accept(new RotationTrace(UUID.randomUUID(), 770, i, Status.NO_TICK_END, 0, CenterLook.NONE, List.of()));
            }
        }
        assertEquals("existing", Files.readString(blocked));
        assertEquals(1, harness.logs.records().size());
        assertTrue(harness.logs.records().getFirst().getMessage().contains("capture stopped"));
    }
}
