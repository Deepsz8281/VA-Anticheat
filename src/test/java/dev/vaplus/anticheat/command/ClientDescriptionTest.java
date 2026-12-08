package dev.vaplus.anticheat.command;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("/ac brand client description")
class ClientDescriptionTest {

    @Test
    @DisplayName("known brands name their client")
    void brands() {
        assertEquals("Vanilla", ClientDescription.clientName("vanilla", List.of()));
        assertEquals("Fabric", ClientDescription.clientName("fabric", List.of()));
        assertEquals("Forge", ClientDescription.clientName("forge", List.of()));
        assertEquals("Forge", ClientDescription.clientName("fml,forge", List.of()));
        assertEquals("NeoForge", ClientDescription.clientName("neoforge", List.of()));
        assertEquals("Lunar Client", ClientDescription.clientName("lunarclient:v2.18.3-2451", List.of()));
        assertEquals("Feather Client", ClientDescription.clientName("Feather Fabric", List.of()));
    }

    @Test
    @DisplayName("a vanilla brand with client channels names the client from the channels")
    void channels() {
        assertEquals("Lunar Client (channel)",
                ClientDescription.clientName("vanilla", List.of("minecraft:register", "lunar:apollo")));
        // a non-vanilla brand wins over the channels
        assertEquals("Fabric", ClientDescription.clientName("fabric", List.of("lunar:apollo")));
    }

    @Test
    @DisplayName("missing, invalid and unknown brands")
    void unknown() {
        assertEquals("Unknown", ClientDescription.clientName("?", List.of()));
        assertEquals("Unknown", ClientDescription.clientName(null, List.of()));
        assertEquals("Invalid brand", ClientDescription.clientName("invalid", List.of()));
        assertEquals("Other", ClientDescription.clientName("mycustomclient", List.of()));
    }

    @Test
    @DisplayName("route: direct, translated older/newer, unknown")
    void route() {
        assertEquals("direct", ClientDescription.route(769, 769));
        assertEquals("older client, translated by Via", ClientDescription.route(767, 769));
        assertEquals("newer client, translated by Via", ClientDescription.route(770, 769));
        assertEquals("unknown", ClientDescription.route(-1, 769));
    }
}
