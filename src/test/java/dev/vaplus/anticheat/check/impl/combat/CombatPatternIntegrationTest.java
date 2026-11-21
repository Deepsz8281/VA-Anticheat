package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.protocol.player.GameMode;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.config.SettingsParser;
import dev.vaplus.anticheat.movement.LookChange;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.Configs;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CombatPatternIntegrationTest {

    private static CheckSettings options(CheckDefaults defaults, Map<String, ?> options) {
        return new CheckSettings(defaults.enabled(), defaults.bufferLimit(), defaults.bufferDecay(),
                defaults.bufferMax(), defaults.vlDecayPerMinute(), defaults.alertVl(), defaults.setbackVl(),
                List.of(), new CheckOptions(options));
    }

    private static final class Clicks {
        final TestContexts.Harness harness = TestContexts.builder()
                .check(AutoclickerCheck.DESCRIPTOR, AutoclickerCheck::new).build();
        final PlayerData player = harness.newPlayer();
        final AutoclickerCheck check = player.checks().get(AutoclickerCheck.class);
        long nanos = 1_000_000_000L;

        Clicks(boolean regular) {
            harness.applySettings(player, d -> options(d.defaults(), Map.of("check-regular", regular)));
        }

        void attack() {
            EntityAttack attack = new EntityAttack();
            attack.assign(1, EntityAttack.Kind.ATTACK, false, 0, 0, 0, nanos);
            player.checks().dispatchAttack(attack);
        }

        void repeat(int count, long interval) {
            for (int i = 0; i < count; i++) {
                nanos += interval;
                attack();
            }
        }
    }

    @Test
    void newOptionsAreDisabledInBundledConfig() {
        var snapshot = SettingsParser.parse(Configs.bundledConfig());
        var aim = snapshot.resolve(AimCheck.DESCRIPTOR).options();
        assertFalse(aim.getBoolean("check-constant", true));
        assertFalse(aim.getBoolean("check-snap-stop", true));
        assertEquals(30, aim.getInt("constant-min-ticks", -1));
        var clicks = snapshot.resolve(AutoclickerCheck.DESCRIPTOR).options();
        assertFalse(clicks.getBoolean("check-regular", true));
        assertEquals(40, clicks.getInt("regular-min-samples", -1));
        assertEquals(List.of(), snapshot.warnings());
    }

    @Test
    void lowerCpsConsistencyUsesFourIndependentWindowsNotFourOverlappingClicks() {
        Clicks clicks = new Clicks(true);
        clicks.attack();
        clicks.repeat(40, 110_000_000L);
        assertEquals(1.0, clicks.check.buffer());
        clicks.repeat(39, 110_000_000L);
        assertEquals(1.0, clicks.check.buffer());
        clicks.repeat(81, 110_000_000L);
        assertEquals(1, clicks.check.violationCount());
        assertTrue(clicks.harness.alerts.alerts().toString().contains("regular"));
    }

    @ParameterizedTest
    @ValueSource(longs = {100_000_000L, 150_000_000L, 200_000_000L})
    void vanillaTickQuantizationIsNeverRegularPatternEvidence(long delay) {
        Clicks clicks = new Clicks(true);
        clicks.repeat(200, delay);
        assertEquals(0.0, clicks.check.buffer());
        assertEquals(0, clicks.check.violationCount());
    }

    @Test
    void lowCpsIsUnchangedWhenRegularOptionIsDisabled() {
        Clicks clicks = new Clicks(false);
        clicks.repeat(200, 110_000_000L);
        assertEquals(0, clicks.check.violationCount());
    }

    @Test
    void noisyHumanDelaysAndShortBatchesAreSilent() {
        Clicks clicks = new Clicks(true);
        for (int i = 0; i < 200; i++) {
            clicks.nanos += (90 + (i * 17 % 70)) * 1_000_000L;
            clicks.attack();
        }
        assertEquals(0, clicks.check.violationCount());
        clicks.repeat(100, 1_000_000L);
        assertEquals(0, clicks.check.violationCount());
    }

    @Test
    void pausesExemptionsAndReloadCannotSpliceShortWindowsTogether() {
        Clicks clicks = new Clicks(true);
        for (int group = 0; group < 8; group++) {
            clicks.repeat(25, 110_000_000L);
            clicks.repeat(1, 2_000_000_000L);
        }
        assertEquals(0.0, clicks.check.buffer());
        clicks.repeat(30, 110_000_000L);
        clicks.player.abilities().applyGameMode(GameMode.SPECTATOR);
        clicks.repeat(1, 110_000_000L);
        clicks.player.abilities().applyGameMode(GameMode.SURVIVAL);
        clicks.repeat(20, 110_000_000L);
        assertEquals(0.0, clicks.check.buffer());
        clicks.harness.applySettings(clicks.player,
                d -> options(d.defaults(), Map.of("check-regular", true)));
        clicks.repeat(20, 110_000_000L);
        assertEquals(0.0, clicks.check.buffer());
    }

    @Test
    void optionalConstantRotationsUseTheExistingAimCheckPipeline() {
        var harness = TestContexts.builder().check(AimCheck.DESCRIPTOR, p -> new AimCheck(p, null)).build();
        PlayerData player = harness.newPlayer();
        harness.applySettings(player, d -> options(d.defaults(), Map.of(
                "check-constant", true, "check-gcd", false, "check-lock", false, "check-snap", false)));
        AimCheck aim = player.checks().get(AimCheck.class);
        float yaw = 0f;
        for (int tick = 0; tick < 95; tick++) {
            EntityAttack attack = new EntityAttack();
            attack.assign(1, EntityAttack.Kind.ATTACK, false, 0, 0, 0, 0L);
            LookChange change = new LookChange();
            change.assign(yaw, 0f, yaw + 2f, 0f, false, 0L);
            yaw += 2f;
            aim.onRotation(change);
            aim.onAttack(attack);
            player.onClientTick();
        }
        assertEquals(1, aim.violationCount());
        assertTrue(harness.alerts.alerts().toString().contains("constant"));
    }

    @Test
    void snapStopsUseTheExistingAimCheckAndNeedThreeCompleteEpisodeBatches() {
        var harness = TestContexts.builder().check(AimCheck.DESCRIPTOR, p -> new AimCheck(p, null)).build();
        PlayerData player = harness.newPlayer();
        harness.applySettings(player, d -> options(d.defaults(), Map.of(
                "check-snap-stop", true, "check-gcd", false, "check-lock", false, "check-snap", false)));
        AimCheck aim = player.checks().get(AimCheck.class);
        float yaw = 0f;
        for (int episode = 0; episode < 24; episode++) {
            LookChange jump = new LookChange();
            jump.assign(yaw, 0f, yaw + 40f, 0f, false, 0L);
            yaw += 40f;
            aim.onRotation(jump);
            EntityAttack attack = new EntityAttack();
            attack.assign(1, EntityAttack.Kind.ATTACK, false, 0, 0, 0, 0L);
            aim.onAttack(attack);
            player.onClientTick();
            LookChange stop = new LookChange();
            stop.assign(yaw, 0f, yaw, 0.05f, false, 0L);
            aim.onRotation(stop);
            player.onClientTick();
            assertEquals(episode == 23 ? 1 : 0, aim.violationCount());
        }
        assertTrue(harness.alerts.alerts().toString().contains("snap-stop"));
    }
}
