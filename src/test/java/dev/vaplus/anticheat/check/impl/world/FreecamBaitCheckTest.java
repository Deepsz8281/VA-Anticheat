package dev.vaplus.anticheat.check.impl.world;

import com.github.retrooper.packetevents.protocol.world.BlockFace;
import dev.vaplus.anticheat.check.impl.world.FreecamBaitFixture.Sent;
import dev.vaplus.anticheat.world.BlockInteraction;
import dev.vaplus.anticheat.world.mirror.WorldMirror;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("FreecamBaitCheck (fake block buried in rock)")
class FreecamBaitCheckTest {

    private static double eyeDistance(FreecamBaitFixture f, FreecamBaitCheck bait) {
        double dx = bait.baitX() + 0.5 - f.player.movement().x();
        double dy = bait.baitY() + 0.5 - (f.player.movement().y() + FreecamCheck.STANDING_EYE_HEIGHT);
        double dz = bait.baitZ() + 0.5 - f.player.movement().z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Tunnels towards the bait in small steps until it is found (or 200 steps passed). */
    private static void digTo(FreecamBaitFixture f, FreecamBaitCheck bait) {
        double targetX = bait.baitX() + 0.5;
        double targetY = bait.baitY() + 0.5 - FreecamCheck.STANDING_EYE_HEIGHT;
        double targetZ = bait.baitZ() + 0.5;
        for (int i = 0; i < 200 && bait.active(); i++) {
            double dx = targetX - f.player.movement().x();
            double dy = targetY - f.player.movement().y();
            double dz = targetZ - f.player.movement().z();
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double step = Math.min(0.5, length) / Math.max(length, 1.0E-9);
            f.moveTo(f.player.movement().x() + dx * step, f.player.movement().y() + dy * step,
                    f.player.movement().z() + dz * step);
        }
    }

    @Test
    @DisplayName("arm sends the fake block to a buried position in range")
    void armPlacesBuriedBait() {
        for (long seed = 1; seed <= 20; seed++) {
            FreecamBaitFixture f = new FreecamBaitFixture(true);
            FreecamBaitCheck bait = f.bait();
            bait.seed(seed);
            assertTrue(bait.arm("test"), "seed " + seed);
            assertTrue(bait.active());
            Sent sent = f.sent.get(0);
            assertEquals(FreecamBaitFixture.CHEST, sent.stateId());
            assertEquals(bait.baitX(), sent.x());
            // shell of 2 opaque blocks: stone ends at y=63
            assertTrue(bait.baitY() <= 61, "buried below the surface, y=" + bait.baitY());
            double distance = eyeDistance(f, bait);
            assertTrue(distance >= FreecamBaitCheck.DEFAULT_MIN_DISTANCE
                    && distance <= FreecamBaitCheck.DEFAULT_MAX_DISTANCE, "distance " + distance);
        }
    }

    @Test
    @DisplayName("no bait without solid, mirrored terrain")
    void noPositionInAir() {
        FreecamBaitFixture f = new FreecamBaitFixture(false);
        assertFalse(f.bait().arm("test"));
        assertTrue(f.sent.isEmpty());
    }

    @Test
    @DisplayName("bait expires after its lifetime and the real block is restored; cooldown applies")
    void expiresAndRestores() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        FreecamBaitCheck bait = f.bait();
        assertTrue(bait.arm("test"));
        f.ticks(FreecamBaitCheck.DEFAULT_LIFETIME_TICKS);
        assertFalse(bait.active());
        assertEquals(2, f.sent.size());
        assertEquals(FreecamBaitFixture.STONE, f.sent.get(1).stateId());
        assertFalse(bait.arm("again"), "cooldown");
        assertEquals(0, bait.violationCount());
    }

    @Test
    @DisplayName("digging straight to two baits in a row flags once")
    void twoApproachesFlag() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        FreecamBaitCheck bait = f.bait();
        assertTrue(bait.arm("test"));
        digTo(f, bait);
        assertFalse(bait.active(), "first find removes the bait");
        assertEquals(1, bait.hits());
        assertEquals(0, bait.violationCount(), "one find never alerts");
        assertEquals(FreecamBaitFixture.STONE, f.sent.get(1).stateId());

        f.ticks(1);
        assertTrue(bait.active(), "follow-up bait placed right away, ignoring the cooldown");
        digTo(f, bait);
        assertEquals(2, bait.hits());
        assertEquals(1, bait.violationCount());
    }

    @Test
    @DisplayName("starting to dig the bait block counts as a find")
    void digIsHit() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        FreecamBaitCheck bait = f.bait();
        assertTrue(bait.arm("test"));
        f.player.interaction().assignDig(BlockInteraction.Kind.DIG_START, bait.baitX(), bait.baitY(),
                bait.baitZ(), BlockFace.UP, 0, 0L);
        f.player.checks().dispatchInteraction(f.player.interaction());
        assertEquals(1, bait.hits());
    }

    @Test
    @DisplayName("walking around on the surface never finds the bait")
    void surfaceWalkIsQuiet() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        FreecamBaitCheck bait = f.bait();
        assertTrue(bait.arm("test"));
        for (int x = -16; x <= 16; x++) {
            for (int z = -16; z <= 16; z += 4) {
                f.moveTo(x + 0.5, 64.0, z + 0.5);
                f.moveTo(x + 0.5, 64.0, z + 2.5);
            }
        }
        assertEquals(0, bait.hits());
    }

    @Test
    @DisplayName("a server-side change of the bait block drops the bait without restoring")
    void serverOverwrite() {
        FreecamBaitFixture f = new FreecamBaitFixture(true);
        FreecamBaitCheck bait = f.bait();
        assertTrue(bait.arm("test"));
        WorldMirror world = f.player.component(f.simulation.worldMirrorKey());
        world.setState(bait.baitX(), bait.baitY(), bait.baitZ(), FreecamBaitFixture.AIR);
        f.ticks(FreecamBaitCheck.VALIDATE_INTERVAL);
        assertFalse(bait.active());
        assertEquals(1, f.sent.size(), "nothing restored, the client already has the real block");
    }
}
