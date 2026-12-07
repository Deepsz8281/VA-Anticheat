package dev.vaplus.anticheat.check.impl.packet;

import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("NoRotate check")
class NoRotateCheckTest {

    private static NoRotateCheck check() {
        return TestContexts.builder().module(new PacketChecksModule()).build()
                .newPlayer().checks().get(NoRotateCheck.class);
    }

    @Test
    @DisplayName("registered in the packet module")
    void registered() {
        assertTrue(List.of(PacketChecksModule.descriptors()).contains(NoRotateCheck.DESCRIPTOR));
        assertTrue(check() != null);
    }

    @Test
    @DisplayName("answering teleports with the old rotation flags")
    void ignoresRotation() {
        NoRotateCheck check = check();
        for (int id = 1; id <= 2; id++) {
            check.onTeleportSent(id, true, 90f, 10f);
            check.onConfirm(id);
            check.onAnswer(0f, 0f);
        }
        assertEquals(1, check.violationCount(), "buffer limit 1: the second ignored teleport flags");
    }

    @Test
    @DisplayName("applied rotations pass, yaw modulo 360 and clamped pitch included")
    void applied() {
        NoRotateCheck check = check();
        for (int id = 1; id <= 10; id++) {
            check.onTeleportSent(id, true, 450f, 120f);
            check.onConfirm(id);
            check.onAnswer(90f, 90f);
        }
        assertEquals(0, check.violationCount());
    }

    @Test
    @DisplayName("relative rotations and unknown teleport ids are not judged")
    void notJudged() {
        NoRotateCheck check = check();
        check.onTeleportSent(1, false, 90f, 10f);
        check.onConfirm(1);
        check.onAnswer(0f, 0f);
        check.onConfirm(77);
        check.onAnswer(0f, 0f);
        assertEquals(0, check.violationCount());
    }
}
