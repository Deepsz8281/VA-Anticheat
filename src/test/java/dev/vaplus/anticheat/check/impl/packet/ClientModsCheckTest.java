package dev.vaplus.anticheat.check.impl.packet;

import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.violation.ViolationAction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ClientModsCheck (cheat clients announced by brand or plugin channels)")
class ClientModsCheckTest {

    private record Fixture(TestContexts.Harness harness, PlayerData player, ClientModsCheck check) {
    }

    private static Fixture fixture() {
        TestContexts.Harness harness = TestContexts.builder()
                .check(ClientModsCheck.DESCRIPTOR, ClientModsCheck::new)
                .build();
        PlayerData player = harness.newPlayer();
        return new Fixture(harness, player, player.checks().get(ClientModsCheck.class));
    }

    static byte[] brand(String value) {
        byte[] text = value.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[text.length + 1];
        payload[0] = (byte) text.length;
        System.arraycopy(text, 0, payload, 1, text.length);
        return payload;
    }

    static byte[] register(String... channels) {
        return String.join("\u0000", channels).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a Meteor brand from the configuration phase is detected at the join")
    void brandAtJoin() {
        Fixture f = fixture();
        f.player().clientBrandPayload(brand("Meteor Client 1.21"));
        f.check().onJoin();

        assertEquals("Meteor Client", f.check().detectedMod());
        assertEquals(1, f.check().violationCount());
    }

    @Test
    @DisplayName("a registered channel of a blocked mod id is detected (wildcard namespace)")
    void channelRegister() {
        Fixture f = fixture();
        f.player().clientBrandPayload(brand("fabric"));
        f.check().onJoin();
        f.check().onPluginMessage(ClientModsCheck.REGISTER, register("fabric:registry/sync", "wdl:init"));

        assertEquals("World Downloader", f.check().detectedMod());
        assertTrue(f.player().clientChannels().contains("wdl:init"));
    }

    @Test
    @DisplayName("legit clients never match: vanilla, fabric with fabric channels, lunar, labymod")
    void legitClients() {
        for (String brandName : List.of("vanilla", "fabric", "lunarclient:v2.18.3-2451", "labymod", "forge")) {
            Fixture f = fixture();
            f.player().clientBrandPayload(brand(brandName));
            f.player().addClientChannels(List.of("fabric:registry/sync", "c:version", "lunar:apollo",
                    "labymod3:main", "minecraft:register"));
            f.check().onJoin();
            assertNull(f.check().detectedMod(), brandName);
            assertEquals(brandName.equals("vanilla") ? 1 : 0, f.check().violationCount(),
                    brandName + ": only the faked vanilla brand with mod channels is flagged");
        }
    }

    @Test
    @DisplayName("a genuine vanilla client (no channels) is never flagged")
    void genuineVanilla() {
        Fixture f = fixture();
        f.player().clientBrandPayload(brand("vanilla"));
        f.check().onJoin();
        assertEquals(0, f.check().violationCount());
    }

    private static ClientModsCheck configured(TestContexts.Harness harness, PlayerData player,
            java.util.Map<String, Object> options) {
        harness.applySettings(player, d -> {
            var base = dev.vaplus.anticheat.check.CheckSettings.of(d.defaults(), List.of());
            return new dev.vaplus.anticheat.check.CheckSettings(base.enabled(), base.bufferLimit(), base.bufferDecay(),
                    base.bufferMax(), base.vlDecayPerMinute(), base.alertVl(), base.setbackVl(), base.actions(),
                    new dev.vaplus.anticheat.check.CheckOptions(options));
        });
        return player.checks().get(ClientModsCheck.class);
    }

    @Test
    @DisplayName("a brand-only match flags but does not kick by default (brand patterns are substrings)")
    void brandOnlyDoesNotKick() {
        Fixture f = fixture();
        f.player().clientBrandPayload(brand("LiquidBounce"));
        f.check().onJoin();
        for (int i = 0; i < ClientModsCheck.KICK_FALLBACK_TICKS; i++) {
            f.player().onClientTick();
        }

        assertEquals("LiquidBounce", f.check().detectedMod());
        assertEquals(1, f.check().violationCount());
        assertFalse(f.check().kickPending());
        assertTrue(f.harness().punishments.actions().stream().noneMatch(a -> a instanceof ViolationAction.Kick));
    }

    @Test
    @DisplayName("a channel match after a brand-only match still kicks")
    void channelAfterBrandKicks() {
        Fixture f = fixture();
        f.player().clientBrandPayload(brand("Meteor Client"));
        f.check().onJoin();
        assertFalse(f.check().kickPending());

        f.check().onPluginMessage(ClientModsCheck.REGISTER, register("meteor-client:main"));
        assertTrue(f.check().kickPending());
        assertEquals(2, f.check().violationCount());
    }

    @Test
    @DisplayName("kick-on-brand: true kicks on a brand match")
    void kickOnBrand() {
        TestContexts.Harness harness = TestContexts.builder()
                .check(ClientModsCheck.DESCRIPTOR, ClientModsCheck::new)
                .build();
        PlayerData player = harness.newPlayer();
        ClientModsCheck check = configured(harness, player, java.util.Map.of("kick-on-brand", true));
        player.clientBrandPayload(brand("LiquidBounce"));
        check.onJoin();

        assertTrue(check.kickPending());
    }

    @Test
    @DisplayName("the kick waits for the join and carries the mod name")
    void kickWithModName() {
        Fixture f = fixture();
        f.player().clientBrandPayload(brand("fabric"));
        f.check().onJoin();
        f.check().onPluginMessage(ClientModsCheck.REGISTER, register("liquidbounce:main"));
        assertTrue(f.check().kickPending(), "no Bukkit player yet");
        assertTrue(f.harness().punishments.executions().isEmpty());

        for (int i = 0; i < ClientModsCheck.KICK_FALLBACK_TICKS; i++) {
            f.player().onClientTick();
        }
        assertFalse(f.check().kickPending());
        ViolationAction action = f.harness().punishments.actions().get(0);
        assertTrue(action instanceof ViolationAction.Kick kick && kick.template().contains("LiquidBounce"), action.toString());
    }

    @Test
    @DisplayName("kick: false only flags")
    void noKick() {
        TestContexts.Harness harness = TestContexts.builder()
                .check(ClientModsCheck.DESCRIPTOR, ClientModsCheck::new)
                .build();
        PlayerData player = harness.newPlayer();
        harness.applySettings(player, d -> {
            var base = dev.vaplus.anticheat.check.CheckSettings.of(d.defaults(), List.of());
            return new dev.vaplus.anticheat.check.CheckSettings(base.enabled(), base.bufferLimit(), base.bufferDecay(),
                    base.bufferMax(), base.vlDecayPerMinute(), base.alertVl(), base.setbackVl(), base.actions(),
                    new dev.vaplus.anticheat.check.CheckOptions(java.util.Map.of("kick", false,
                            "blocked-mods", List.of("Test Mod = channel:testmod:*"))));
        });
        ClientModsCheck check = player.checks().get(ClientModsCheck.class);
        check.onPluginMessage("testmod:hello", new byte[0]);

        assertEquals("Test Mod", check.detectedMod());
        assertFalse(check.kickPending());
    }

    @Test
    @DisplayName("rule parsing: brand text is a substring, channels are exact unless wildcarded")
    void parsing() {
        List<ClientModsCheck.Rule> rules = ClientModsCheck.parse(List.of(
                "A = brand:abc, channel:x:y", "broken", "B = nothing:here", "= brand:c"));
        assertEquals(1, rules.size());
        assertTrue(rules.get(0).brands().get(0).matcher("my abc client").matches());
        assertTrue(rules.get(0).channels().get(0).matcher("x:y").matches());
        assertFalse(rules.get(0).channels().get(0).matcher("x:yz").matches());
    }

    @Test
    @DisplayName("register payloads split into channel names; brand messages tell nothing")
    void channelsOf() {
        assertEquals(List.of("a:b", "c:d"), ClientModsCheck.channelsOf("minecraft:register", register("a:b", "c:d")));
        assertEquals(List.of("mod:ping"), ClientModsCheck.channelsOf("mod:ping", new byte[]{1}));
        assertEquals(List.of(), ClientModsCheck.channelsOf("minecraft:brand", brand("x")));
    }

    // ---------------------------------------------------------------- bypass attempts

    @Test
    @DisplayName("bypass: a register payload padded with thousands of junk channels still gets judged")
    void paddedRegister() {
        Fixture f = fixture();
        String[] channels = new String[3001];
        for (int i = 0; i < 3000; i++) {
            channels[i] = "junk:c" + i;
        }
        channels[3000] = "meteor-client:hello";
        f.check().onPluginMessage(ClientModsCheck.REGISTER, register(channels));
        assertEquals("Meteor Client", f.check().detectedMod());
    }

    @Test
    @DisplayName("bypass: padding in the configuration phase does not hide a channel either")
    void paddedPreJoin() {
        Fixture f = fixture();
        List<String> channels = new java.util.ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            channels.add("junk:c" + i);
        }
        channels.add("liquidbounce:main");
        f.player().addClientChannels(channels);
        f.player().preJoinChannels(channels);
        f.check().onJoin();
        assertEquals("LiquidBounce", f.check().detectedMod());
    }

    @Test
    @DisplayName("bypass: separators, colour codes and look-alike letters in the brand")
    void obfuscatedBrands() {
        for (String obfuscated : List.of("M.e-t e o r", "§bMeteor", "Mеteor", "Liquid Bounce", "W​urst")) {
            Fixture f = fixture();
            f.player().clientBrandPayload(brand(obfuscated));
            f.check().onJoin();
            assertTrue(f.check().detectedMod() != null, obfuscated);
        }
    }

    @Test
    @DisplayName("folding keeps legit brands harmless")
    void foldLegit() {
        assertEquals("lunarclientv2183", ClientModsCheck.fold("lunarclient:v2.18.3"));
        assertEquals("fabric", ClientModsCheck.fold("fabric"));
    }
}
