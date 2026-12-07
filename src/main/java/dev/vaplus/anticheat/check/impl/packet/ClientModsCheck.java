package dev.vaplus.anticheat.check.impl.packet;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.violation.ViolationAction;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * ClientMods: cheat clients and forbidden mods that announce themselves through their brand
 * ({@code minecraft:brand}) or the plugin channels they register ({@code minecraft:register},
 * configuration and play phase) or send on.
 *
 * <p>Each {@code blocked-mods} entry is {@code "Name = pattern, pattern"} with patterns
 * {@code brand:<text>} (case-insensitive; without {@code *} the brand only has to contain the text)
 * and {@code channel:<channel>} (case-insensitive; {@code *} is a wildcard, so
 * {@code meteor-client:*} covers every channel of that namespace). Every match is a violation. A
 * channel match also kicks (with {@code kick: true}) with {@code kick-message} ({@code %mod%} = the
 * entry's name) once the player has joined; a brand match kicks only with {@code kick-on-brand: true}.
 * Brand patterns match anywhere in the brand, also after folding away separators, so a legit
 * launcher or modpack brand can contain a blocked name by accident; channels are namespaced and
 * precise. Brands and channels are trivial to hide, so this only catches clients that announce
 * themselves; it can never hit a vanilla client, which registers no channels.
 *
 * <p>{@code vanilla-spoof} (flag only): the brand is exactly {@code vanilla}, yet the client registered
 * non-{@code minecraft:} channels. A vanilla client has none; a modded client faking its brand does.
 */
public final class ClientModsCheck extends Check implements PacketCheck, OutboundPacketCheck, ClientTickCheck {

    public static final String REGISTER = "minecraft:register";
    public static final String LEGACY_REGISTER = "REGISTER";

    public static final List<String> DEFAULT_BLOCKED = List.of(
            "Wurst = brand:wurst, channel:wurst:*",
            "Meteor Client = brand:meteor, channel:meteor-client:*, channel:meteor:*",
            "LiquidBounce = brand:liquidbounce, channel:liquidbounce:*",
            "Aristois = brand:aristois, channel:aristois:*",
            "Impact = brand:impact, channel:impact:*",
            "Future = brand:future, channel:future:*",
            "Inertia = brand:inertia, channel:inertia:*",
            "Sigma = brand:sigma, channel:sigma:*",
            "RusherHack = brand:rusherhack, channel:rusherhack:*",
            "World Downloader = channel:wdl:*, channel:wdl|*",
            "Baritone = channel:baritone:*",
            "Freecam = channel:freecam:*",
            "X-Ray = channel:xray:*");

    public static final String DEFAULT_KICK_MESSAGE = "<red>Forbidden client modification detected: "
            + "<yellow>%mod%</yellow><newline><gray>Please remove this mod and reconnect.";

    /**
     * Channels judged per register payload. A serverbound custom payload is at most 32767 bytes, so
     * a payload never holds more names than this: padding it with junk names cannot push the cheat's
     * own channel out of judgement (only the displayed list is capped).
     */
    public static final int MAX_JUDGED_CHANNELS = 32768;

    /** Without the Bukkit player (tests, very slow joins) the kick still happens after this many ticks. */
    static final int KICK_FALLBACK_TICKS = 100;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("clientmods", CheckCategory.PACKET)
            .displayName("ClientMods")
            .description("Cheat clients and forbidden mods announced by brand or plugin channels")
            .defaults(CheckDefaults.of(CheckCategory.PACKET).withBufferLimit(0.0))
            .build();

    /** One configured mod: a name and its brand / channel patterns. */
    record Rule(String name, List<Pattern> brands, List<Pattern> channels) {
    }

    private List<Rule> rules = List.of();
    private boolean kick = true;
    private boolean kickOnBrand;
    private boolean vanillaSpoof = true;
    private String kickMessage = DEFAULT_KICK_MESSAGE;

    private boolean brandJudged;
    private boolean spoofJudged;
    private String detected;
    private String channelDetected;
    private String pendingKick;
    private int pendingTicks;

    public ClientModsCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        List<String> entries = options.contains("blocked-mods") ? options.getStringList("blocked-mods") : DEFAULT_BLOCKED;
        rules = parse(entries);
        kick = options.getBoolean("kick", true);
        kickOnBrand = options.getBoolean("kick-on-brand", false);
        vanillaSpoof = options.getBoolean("check-vanilla-spoof", true);
        String message = options.getString("kick-message", DEFAULT_KICK_MESSAGE);
        kickMessage = message == null || message.isBlank() ? DEFAULT_KICK_MESSAGE : message;
    }

    /** Parses {@code "Name = brand:x, channel:y"} entries; malformed parts are skipped. */
    static List<Rule> parse(List<String> entries) {
        List<Rule> parsed = new ArrayList<>();
        for (String entry : entries) {
            if (entry == null) {
                continue;
            }
            int equals = entry.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String name = entry.substring(0, equals).strip();
            List<Pattern> brands = new ArrayList<>();
            List<Pattern> channels = new ArrayList<>();
            for (String part : entry.substring(equals + 1).split(",")) {
                String token = part.strip();
                int colon = token.indexOf(':');
                if (colon <= 0 || colon == token.length() - 1) {
                    continue;
                }
                String kind = token.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                String value = token.substring(colon + 1).strip().toLowerCase(Locale.ROOT);
                if (kind.equals("brand")) {
                    brands.add(glob(value.contains("*") ? value : "*" + value + "*"));
                } else if (kind.equals("channel")) {
                    channels.add(glob(value));
                }
            }
            if (!name.isEmpty() && (!brands.isEmpty() || !channels.isEmpty())) {
                parsed.add(new Rule(name, List.copyOf(brands), List.copyOf(channels)));
            }
        }
        return List.copyOf(parsed);
    }

    private static Pattern glob(String value) {
        StringBuilder regex = new StringBuilder();
        for (String piece : value.split("\\*", -1)) {
            if (!regex.isEmpty()) {
                regex.append(".*");
            }
            regex.append(Pattern.quote(piece));
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    /**
     * Channel names a plugin message tells about: the names inside a register payload (NUL separated),
     * otherwise the message's own channel. Brand and unregister messages tell nothing.
     */
    public static List<String> channelsOf(String channel, byte[] data) {
        if (channel == null || channel.equals(ClientBrandCheck.CHANNEL)
                || channel.equalsIgnoreCase("minecraft:unregister") || channel.equals("UNREGISTER")) {
            return List.of();
        }
        if (!channel.equals(REGISTER) && !channel.equals(LEGACY_REGISTER)) {
            return List.of(channel);
        }
        if (data == null || data.length == 0) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String name : new String(data, StandardCharsets.UTF_8).split("\u0000")) {
            String trimmed = name.strip();
            if (!trimmed.isEmpty()) {
                names.add(trimmed);
            }
            if (names.size() >= MAX_JUDGED_CHANNELS) {
                break;
            }
        }
        return names;
    }

    // ------------------------------------------------------------------ packets

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.JOIN_GAME) {
            onJoin();
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE) {
            WrapperPlayClientPluginMessage packet = new WrapperPlayClientPluginMessage(event);
            onPluginMessage(packet.getChannelName(), packet.getData());
        }
    }

    /** Primitive entry point (tests): the join, with everything the configuration phase collected. */
    void onJoin() {
        judgeBrand();
        List<String> channels = new ArrayList<>(player.preJoinChannels());
        channels.addAll(player.clientChannels());
        judgeChannels(channels);
        judgeSpoof(channels);
    }

    /** Primitive entry point (tests): a play-phase plugin message. */
    void onPluginMessage(String channel, byte[] data) {
        if (ClientBrandCheck.CHANNEL.equals(channel)) {
            if (player.clientBrandPayload() == null) {
                player.clientBrandPayload(data);
            }
            judgeBrand();
            return;
        }
        List<String> channels = channelsOf(channel, data);
        if (channels.isEmpty()) {
            return;
        }
        player.addClientChannels(channels);
        judgeChannels(channels);
        judgeSpoof(channels);
    }

    private void judgeBrand() {
        if (brandJudged || detected != null || player.clientBrandPayload() == null) {
            return;
        }
        brandJudged = true;
        String brand = ClientBrandCheck.decode(player.clientBrandPayload());
        if (brand == null) {
            return;
        }
        String lower = brand.toLowerCase(Locale.ROOT);
        String folded = fold(brand);
        for (Rule rule : rules) {
            for (Pattern pattern : rule.brands()) {
                if (pattern.matcher(lower).matches() || pattern.matcher(folded).matches()) {
                    detect(rule, "brand=" + brand, false);
                    return;
                }
            }
        }
    }

    /**
     * Brand as letters and digits only: formatting codes, separators, zero-width characters and
     * look-alike letters ("M.e-t eor", "§bMeteor", Cyrillic "е") cannot hide a blocked name.
     */
    static String fold(String brand) {
        String text = java.text.Normalizer.normalize(brand.replaceAll("[§&][0-9a-fk-orA-FK-OR]", ""),
                java.text.Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = confusable(text.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Cyrillic and Greek letters that render like Latin ones. */
    private static char confusable(char c) {
        return switch (c) {
            case 'а', 'α' -> 'a';
            case 'е', 'ε' -> 'e';
            case 'о', 'ο' -> 'o';
            case 'р', 'ρ' -> 'p';
            case 'с' -> 'c';
            case 'у' -> 'y';
            case 'х', 'χ' -> 'x';
            case 'і', 'ι' -> 'i';
            case 'ѕ' -> 's';
            case 'т', 'τ' -> 't';
            case 'к', 'κ' -> 'k';
            case 'м' -> 'm';
            case 'н' -> 'h';
            case 'в' -> 'b';
            case 'ν' -> 'v';
            case 'ј' -> 'j';
            default -> c;
        };
    }

    private void judgeChannels(List<String> channels) {
        if (channelDetected != null) {
            return;
        }
        for (String channel : channels) {
            String lower = channel.replaceAll("[\\s\\p{Cntrl}]", "").toLowerCase(Locale.ROOT);
            for (Rule rule : rules) {
                for (Pattern pattern : rule.channels()) {
                    if (pattern.matcher(lower).matches()) {
                        detect(rule, "channel=" + channel, true);
                        return;
                    }
                }
            }
        }
    }

    private void judgeSpoof(List<String> channels) {
        if (!vanillaSpoof || spoofJudged || player.clientBrandPayload() == null) {
            return;
        }
        String brand = ClientBrandCheck.decode(player.clientBrandPayload());
        if (!"vanilla".equals(brand)) {
            return;
        }
        for (String channel : channels) {
            if (!channel.toLowerCase(Locale.ROOT).startsWith("minecraft:")) {
                spoofJudged = true;
                violation("vanilla-spoof brand=vanilla channel=" + channel);
                return;
            }
        }
    }

    /**
     * A blocked mod matched. A brand match only flags unless {@code kick-on-brand}: brand patterns
     * are substrings and can hit a harmless brand. A later channel match still judges (and kicks).
     */
    private void detect(Rule rule, String evidence, boolean byChannel) {
        if (detected == null) {
            detected = rule.name();
        }
        if (byChannel) {
            channelDetected = rule.name();
        }
        violation("mod=" + rule.name() + " " + evidence);
        if (kick && (byChannel || kickOnBrand) && pendingKick == null) {
            pendingKick = rule.name();
            pendingTicks = 0;
            tryKick();
        }
    }

    @Override
    public void onClientTick() {
        if (pendingKick != null) {
            pendingTicks++;
            tryKick();
        }
    }

    /** Kicks once the Bukkit player exists, so the message reaches the client. */
    private void tryKick() {
        if (pendingKick == null || (player.bukkitPlayer() == null && pendingTicks < KICK_FALLBACK_TICKS)) {
            return;
        }
        String mod = pendingKick;
        pendingKick = null;
        if (player.claimKick(player.context().time().nanoTime())) {
            String template = kickMessage.replace("%mod%", mod.replace("<", "").replace(">", ""));
            player.context().punishments().execute(new ViolationAction.Kick(template), player, this, violationLevel());
        }
    }

    /** Name of the detected mod, or {@code null} (tests, diagnostics). */
    public String detectedMod() {
        return detected;
    }

    /** Whether a kick is still waiting for the player to finish joining (tests). */
    boolean kickPending() {
        return pendingKick != null;
    }
}
