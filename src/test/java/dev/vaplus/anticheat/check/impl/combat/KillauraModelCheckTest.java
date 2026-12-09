package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.testutil.TestContexts.Harness;
import dev.vaplus.anticheat.violation.ActionThreshold;
import dev.vaplus.anticheat.violation.ViolationAction;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KillauraModelCheckTest {

    private static final int TARGET = 21;
    private static final int OTHER_TARGET = 22;
    private static final String MODEL_HEADER = """
            version=2
            features=yaw_miss,attack_speed,cadence_stability
            threshold=0.65
            """;

    private record Fixture(Harness harness, PlayerData player, KillauraModelCheck check) {
        void configure(boolean shadow) {
            List<ActionThreshold> actions = List.of(new ActionThreshold(1, 0, List.of(new ViolationAction.Kick(null))));
            harness.applySettings(player, desc -> desc == KillauraModelCheck.DESCRIPTOR
                    ? new CheckSettings(true, 3, 0.1, 10, 0, 1, -1, actions,
                            new CheckOptions(Map.of("log-only", shadow)))
                    : CheckSettings.of(desc.defaults().withEnabled(false), List.of()));
        }

        void window(int entity, float before, float after, long lookDelayMillis) {
            window(entity, before, after, lookDelayMillis, 250);
        }

        void window(int entity, float before, float after, long lookDelayMillis, long attackIntervalMillis) {
            for (int i = 0; i < 8; i++) {
                player.movement().applyRotation(before, 0.0f);
                player.entityAttack().assign(entity, EntityAttack.Kind.ATTACK, false, 0, 0, 0,
                        harness.time.nanoTime());
                player.checks().dispatchAttack(player.entityAttack());
                harness.time.advanceMillis(lookDelayMillis);
                if (Float.isNaN(after)) {
                    player.checks().dispatchClientTick();
                } else {
                    player.movement().applyRotation(after, 0.0f);
                    player.lookChange().assign(before, 0.0f, after, 0.0f, false, harness.time.nanoTime());
                    player.checks().dispatchRotation(player.lookChange());
                }
                harness.time.advanceMillis(attackIntervalMillis - lookDelayMillis);
            }
        }
    }

    private static Fixture fixture() throws IOException {
        // Both aim patterns are perfect similarity matches; only one passes the independent aim gate.
        KillauraModel model = KillauraModel.load(input(MODEL_HEADER + "profiles=0,0.87,1;1,0.87,1\n"));
        SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
        VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
        Harness harness = TestContexts.builder()
                .check(KillauraModelCheck.DESCRIPTOR, player -> new KillauraModelCheck(player, visibility.nearbyKey(), model))
                .module(simulation).module(visibility).build();
        PlayerData player = harness.newPlayer();
        player.movement().applyPosition(0, 64, 0);
        NearbyPlayers tracked = player.component(visibility.nearbyKey());
        tracked.spawn(TARGET, 0, 64, 2.5);
        tracked.spawn(OTHER_TARGET, 0, 64, 2.75);
        return new Fixture(harness, player, player.checks().get(KillauraModelCheck.class));
    }

    @Test
    void reportsOnlyAfterTwoWindowsAndDoesNotExecuteActions() throws IOException {
        Fixture f = fixture();
        f.configure(true);
        f.window(TARGET, -45.0f, Float.NaN, 100);
        assertEquals(0, f.check.violationCount());
        f.window(TARGET, -45.0f, Float.NaN, 100);
        assertEquals(1, f.check.violationCount());
        assertTrue(f.harness.alerts.alerts().getFirst().details().startsWith("[shadow] v2 similarity="));
        assertEquals(1, f.harness.processor.metrics().detail(f.check.slot(), "killaura-model").shadowFlags());
        assertTrue(f.harness.punishments.kicks().isEmpty());
        assertTrue(f.harness.setbacks.requests().isEmpty());
    }

    @Test
    void disabledByDefaultAndRequiresShadowEvenIfExplicitlyEnabled() throws IOException {
        Fixture f = fixture();
        assertFalse(f.check.enabled());
        f.configure(false);
        f.window(TARGET, -45.0f, -45.0f, 25);
        f.window(TARGET, -45.0f, -45.0f, 25);
        assertEquals(0, f.check.violationCount());
    }

    @Test
    void timelyLookCompensatesAnAttackAndCadenceAloneIsNotAFlag() throws IOException {
        Fixture f = fixture();
        f.configure(true);
        f.window(TARGET, -45.0f, 0.0f, 25);
        f.window(TARGET, -45.0f, 0.0f, 25);
        assertEquals(0, f.check.violationCount());
        f.window(TARGET, -45.0f, 0.0f, 90);
        f.window(TARGET, -45.0f, 0.0f, 90);
        assertEquals(1, f.check.violationCount(), "a look outside the compensation window does not undo a sample");
    }

    @Test
    void dissimilarWindowBreaksTheStreakEvenWithAimMiss() throws IOException {
        Fixture f = fixture();
        f.configure(true);
        f.window(TARGET, -45.0f, -45.0f, 25);
        f.window(TARGET, -45.0f, -45.0f, 25, 900);
        f.window(TARGET, -45.0f, -45.0f, 25);
        assertEquals(0, f.check.violationCount());
        f.window(TARGET, -45.0f, -45.0f, 25);
        assertEquals(1, f.check.violationCount());
    }

    @Test
    void targetChangesUnknownTargetsAndCombatPausesBreakTheStreak() throws IOException {
        Fixture f = fixture();
        f.configure(true);
        for (int entity : new int[]{TARGET, 999, TARGET, OTHER_TARGET}) {
            f.window(entity, -45.0f, -45.0f, 25);
            assertEquals(0, f.check.violationCount());
        }
        f.harness.time.advanceSeconds(3);
        f.window(OTHER_TARGET, -45.0f, -45.0f, 25);
        assertEquals(0, f.check.violationCount());
        f.window(OTHER_TARGET, -45.0f, -45.0f, 25);
        assertEquals(1, f.check.violationCount());
    }

    @Test
    void loadsBundledV2ProfilesAndScoresByDistanceToNearestProfile() throws IOException {
        assertNotNull(KillauraModel.bundled());
        String profiles = "profiles=0.2,0.4,0.6;0.8,0.8,0.8\n";
        KillauraModel parsed = KillauraModel.load(input(MODEL_HEADER + profiles));
        assertEquals(0.65, parsed.threshold());
        assertEquals(0.9, parsed.similarity(0.3, 0.4, 0.6), 1.0e-12);
        assertEquals(1.0, parsed.similarity(0.8, 0.8, 0.8), 1.0e-12);
        assertEquals(0.0, parsed.similarity(1.0, 0.0, 0.0), 1.0e-12);
    }

    @Test
    void rejectsLegacyAndMalformedArtifacts() {
        String valid = MODEL_HEADER + "profiles=0.2,0.4,0.6\n";
        assertThrows(IOException.class, () -> KillauraModel.load(input(valid.replace("version=2", "version=1"))));
        assertThrows(IOException.class, () -> KillauraModel.load(input(valid.replace("yaw_miss,attack_speed",
                "attack_speed,yaw_miss"))));
        assertThrows(IOException.class, () -> KillauraModel.load(input(valid.replace("threshold=0.65", "threshold=1"))));
        for (String invalid : List.of("", "0.2,0.4", "0.2,0.4,0.6,0.8", "NaN,0.4,0.6", "0.2,1.1,0.6",
                "0.2,0.4,0.6;".repeat(8) + "0.2,0.4,0.6")) {
            assertThrows(IOException.class, () -> KillauraModel.load(input(MODEL_HEADER + "profiles=" + invalid)));
        }
        assertThrows(IOException.class, () -> KillauraModel.load(null));
    }

    @Test
    void sharedFeatureScales() {
        assertEquals(0.5, KillauraModel.yawMiss(350, 0, 5), 1.0e-12);
        assertEquals(0.5, KillauraModel.attackSpeed(525), 1.0e-12);
        assertEquals(0.6, KillauraModel.cadenceStability(250, 65_000), 1.0e-12);
    }

    private static ByteArrayInputStream input(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII));
    }
}
