package dev.vaplus.anticheat.check.impl.packet;

import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PingSpoof, Backtrack and AntiAFK checks")
class NewPacketChecksTest {

    private static final long MS = 1_000_000L;

    private static final class Fixture {
        final TestContexts.Harness harness = TestContexts.builder().module(new PacketChecksModule()).build();
        final PlayerData player = harness.newPlayer();

        <T extends dev.vaplus.anticheat.check.Check> T check(Class<T> type) {
            return player.checks().get(type);
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                player.onClientTick();
            }
        }
    }

    @Test
    @DisplayName("the packet module registers all three (plus AutoTool and AutoFish)")
    void registered() {
        List<?> ids = List.of(PacketChecksModule.descriptors());
        assertTrue(ids.contains(PingSpoofCheck.DESCRIPTOR));
        assertTrue(ids.contains(BacktrackCheck.DESCRIPTOR));
        assertTrue(ids.contains(AntiAfkCheck.DESCRIPTOR));
        Fixture f = new Fixture();
        assertTrue(f.check(PingSpoofCheck.class) != null && f.check(BacktrackCheck.class) != null
                && f.check(AntiAfkCheck.class) != null);
    }

    @Nested
    @DisplayName("PingSpoof")
    class PingSpoof {

        private void keepAlive(PingSpoofCheck check, long id, long rttMillis, long markerRtt) {
            long sent = id * 20_000L * MS;
            check.onKeepAliveSent(id, sent);
            check.onKeepAliveAnswer(id, sent + rttMillis * MS, markerRtt);
        }

        @Test
        @DisplayName("keep-alives held far longer than the markers flag (fake ping)")
        void heldKeepAlive() {
            Fixture f = new Fixture();
            PingSpoofCheck check = f.check(PingSpoofCheck.class);
            for (long id = 1; id <= 4; id++) {
                keepAlive(check, id, 800, 50);
            }
            assertEquals(1, check.violationCount());
            assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == check && a.details().startsWith("keepalive")));
        }

        @Test
        @DisplayName("markers held far longer than the keep-alive flag (transactions)")
        void heldMarkers() {
            Fixture f = new Fixture();
            PingSpoofCheck check = f.check(PingSpoofCheck.class);
            for (long id = 1; id <= 4; id++) {
                keepAlive(check, id, 60, 900);
            }
            assertEquals(1, check.violationCount());
            assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == check && a.details().startsWith("transaction")));
        }

        @Test
        @DisplayName("matching round trips, high but equal pings and unknown ids never flag")
        void legit() {
            Fixture f = new Fixture();
            PingSpoofCheck check = f.check(PingSpoofCheck.class);
            for (long id = 1; id <= 20; id++) {
                keepAlive(check, id, 80 + id % 3 * 20, 60);
                keepAlive(check, id + 100, 600, 450);
            }
            check.onKeepAliveAnswer(999, 5_000 * MS, 50);
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("keep-alives held back by a window freeze (no client ticks) do not flag")
        void windowFreeze() {
            Fixture f = new Fixture();
            PingSpoofCheck check = f.check(PingSpoofCheck.class);
            for (long id = 1; id <= 6; id++) {
                long sent = id * 20_000L * MS;
                check.onClientTickAt(sent - 50 * MS);
                check.onKeepAliveSent(id, sent);
                // the main thread sits in pollEvents for 2.5 s, then the answer leads the next tick
                check.onKeepAliveAnswer(id, sent + 2_560 * MS, 60);
                check.onClientTickAt(sent + 2_570 * MS);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("keep-alives held while the client keeps ticking still flag")
        void heldWhileTicking() {
            Fixture f = new Fixture();
            PingSpoofCheck check = f.check(PingSpoofCheck.class);
            for (long id = 1; id <= 4; id++) {
                long sent = id * 20_000L * MS;
                for (long t = 0; t <= 800; t += 50) {
                    check.onClientTickAt(sent - 50 * MS + t * MS);
                }
                check.onKeepAliveSent(id, sent);
                check.onKeepAliveAnswer(id, sent + 800 * MS, 50);
            }
            assertEquals(1, check.violationCount());
        }

        @Test
        @DisplayName("a single slow keep-alive among normal ones does not flag")
        void singleSpike() {
            Fixture f = new Fixture();
            PingSpoofCheck check = f.check(PingSpoofCheck.class);
            for (long id = 1; id <= 20; id++) {
                keepAlive(check, id, id % 2 == 0 ? 900 : 70, 60);
            }
            assertEquals(0, check.violationCount());
        }
    }

    @Nested
    @DisplayName("Backtrack")
    class Backtrack {

        private void samples(BacktrackCheck check, int count, long rtt, boolean combat) {
            for (int i = 0; i < count; i++) {
                check.onSample(rtt + i % 3, combat);
            }
        }

        @Test
        @DisplayName("round trip that only rises in fights flags")
        void combatOnlyLag() {
            Fixture f = new Fixture();
            BacktrackCheck check = f.check(BacktrackCheck.class);
            samples(check, 30, 50, false);
            samples(check, 15, 400, true);
            samples(check, 15, 400, true);
            assertEquals(1, check.violationCount());
        }

        @Test
        @DisplayName("slightly higher combat ping and constant high ping never flag")
        void legit() {
            Fixture f = new Fixture();
            BacktrackCheck check = f.check(BacktrackCheck.class);
            samples(check, 40, 50, false);
            samples(check, 60, 120, true);
            samples(check, 40, 400, false);
            samples(check, 60, 450, true);
            assertEquals(0, check.violationCount());
            assertEquals(0.0, check.buffer());
        }

        private void samplesAt(BacktrackCheck check, int count, long rtt, boolean combat, long seconds) {
            for (int i = 0; i < count; i++) {
                check.onSample(rtt + i % 3, combat, seconds * 1_000_000_000L + i);
            }
        }

        @Test
        @DisplayName("a nonstop fighter is not judged against an idle baseline older than max-sample-age")
        void staleIdleBaseline() {
            Fixture f = new Fixture();
            BacktrackCheck check = f.check(BacktrackCheck.class);
            samplesAt(check, 30, 50, false, 0);
            // the connection got worse two minutes later, while the player fights without pause
            samplesAt(check, 40, 400, true, 120);
            assertEquals(0, check.violationCount());
            assertEquals(0.0, check.buffer());
        }

        @Test
        @DisplayName("a fresh idle baseline still catches combat-only lag")
        void freshIdleBaseline() {
            Fixture f = new Fixture();
            BacktrackCheck check = f.check(BacktrackCheck.class);
            samplesAt(check, 30, 50, false, 0);
            samplesAt(check, 30, 400, true, 30);
            assertEquals(1, check.violationCount());
        }

        @Test
        @DisplayName("without enough idle samples nothing is judged")
        void needsBaseline() {
            Fixture f = new Fixture();
            BacktrackCheck check = f.check(BacktrackCheck.class);
            samples(check, 5, 50, false);
            samples(check, 100, 900, true);
            assertEquals(0, check.violationCount());
        }
    }

    @Nested
    @DisplayName("AntiAFK")
    class AntiAfk {

        @Test
        @DisplayName("swings at exactly equal intervals flag")
        void periodicSwings() {
            Fixture f = new Fixture();
            AntiAfkCheck check = f.check(AntiAfkCheck.class);
            for (int i = 0; i < 25; i++) {
                check.onSwing();
                f.ticks(40);
            }
            assertTrue(check.violationCount() >= 1, "violations=" + check.violationCount());
            assertTrue(f.harness.alerts.alerts().stream().anyMatch(a -> a.check() == check && a.details().startsWith("periodic")));
        }

        @Test
        @DisplayName("swings with human jitter and fast clicking never flag")
        void humanSwings() {
            Fixture f = new Fixture();
            AntiAfkCheck check = f.check(AntiAfkCheck.class);
            int[] gaps = {40, 41, 39, 40, 42, 40, 38, 40, 41};
            for (int i = 0; i < 60; i++) {
                check.onSwing();
                f.ticks(gaps[i % gaps.length]);
            }
            for (int i = 0; i < 60; i++) {
                check.onSwing();
                f.ticks(3);
            }
            assertEquals(0, check.violationCount());
        }

        @Test
        @DisplayName("a perfectly constant spin flags, a varying turn does not")
        void spin() {
            Fixture f = new Fixture();
            AntiAfkCheck check = f.check(AntiAfkCheck.class);
            float yaw = 0.0f;
            for (int i = 0; i < 2 * AntiAfkCheck.DEFAULT_SPIN_TICKS + 2; i++) {
                check.onRotation(yaw, 10.0f);
                yaw += 4.0f;
            }
            assertTrue(check.violationCount() >= 1);

            Fixture g = new Fixture();
            AntiAfkCheck human = g.check(AntiAfkCheck.class);
            yaw = 0.0f;
            for (int i = 0; i < 1000; i++) {
                human.onRotation(yaw, 10.0f);
                yaw += 4.0f + (i % 5) * 0.3f;
            }
            assertEquals(0, human.violationCount());
        }
    }
}
