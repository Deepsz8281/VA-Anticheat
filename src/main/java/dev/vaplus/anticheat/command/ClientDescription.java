package dev.vaplus.anticheat.command;

import java.util.List;
import java.util.Locale;

/**
 * Turns a client's self-reported brand and plugin channels into a readable client name for
 * {@code /ac brand}. Both are trivial to fake: this is a hint for staff, not a detection.
 */
public final class ClientDescription {

    /** Brand or channel fragment (lower case) and the client it names; the first match wins. */
    private static final String[][] KNOWN = {
            {"lunarclient", "Lunar Client"},
            {"lunar:", "Lunar Client"},
            {"feather", "Feather Client"},
            {"badlion", "Badlion Client"},
            {"labymod", "LabyMod"},
            {"pvplounge", "PvPLounge Client"},
            {"salwyrr", "Salwyrr Client"},
            {"essential", "Essential"},
            {"neoforge", "NeoForge"},
            {"forge", "Forge"},
            {"fml", "Forge"},
            {"quilt", "Quilt"},
            {"fabric", "Fabric"},
            {"vanilla", "Vanilla"},
    };

    private ClientDescription() {
    }

    /**
     * The client name from the brand, falling back to the channels for a client that keeps a
     * vanilla brand; "Unknown" without a brand.
     */
    public static String clientName(String brand, List<String> channels) {
        String lower = brand == null ? "" : brand.toLowerCase(Locale.ROOT);
        String fromBrand = match(lower);
        if (fromBrand != null && !fromBrand.equals("Vanilla")) {
            return fromBrand;
        }
        for (String channel : channels) {
            String fromChannel = match(channel.toLowerCase(Locale.ROOT));
            if (fromChannel != null && !fromChannel.equals("Vanilla")) {
                return fromChannel + " (channel)";
            }
        }
        if (fromBrand != null) {
            return fromBrand;
        }
        if (lower.isEmpty() || lower.equals("?")) {
            return "Unknown";
        }
        return lower.equals("invalid") ? "Invalid brand" : "Other";
    }

    private static String match(String text) {
        if (text.isEmpty()) {
            return null;
        }
        for (String[] entry : KNOWN) {
            if (text.contains(entry[0])) {
                return entry[1];
            }
        }
        return null;
    }

    /**
     * The connection route: direct when the client speaks the server's protocol, otherwise
     * translated (ViaVersion or ViaBackwards). Unknown protocols ({@code <= 0}) say so.
     */
    public static String route(int clientProtocol, int serverProtocol) {
        if (clientProtocol <= 0 || serverProtocol <= 0) {
            return "unknown";
        }
        if (clientProtocol == serverProtocol) {
            return "direct";
        }
        return clientProtocol < serverProtocol ? "older client, translated by Via" : "newer client, translated by Via";
    }
}
