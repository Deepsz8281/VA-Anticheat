package dev.vaplus.anticheat.dev;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code /spawnbot [name]}, {@code /spawnbot remove <name|all>}, {@code /spawnbot list}
 * (developer builds only, permission {@code ac.dev.spawnbot}).
 */
public final class SpawnBotCommand extends Command {

    public static final String PERMISSION = "ac.dev.spawnbot";

    private final BotManager bots;
    private int counter;

    public SpawnBotCommand(BotManager bots) {
        super("spawnbot", "VA+ developer: spawn an AFK, immortal test player",
                "/spawnbot [name] | /spawnbot remove <name|all> | /spawnbot list", List.of("vabot"));
        this.bots = bots;
        setPermission(PERMISSION);
    }

    @Override
    public boolean execute(@NotNull CommandSender sender, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage(Component.text("Keine Berechtigung.", NamedTextColor.RED));
            return true;
        }
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";
        if (sub.equals("list")) {
            sender.sendMessage(Component.text("Bots: " + (bots.names().isEmpty() ? "-" : String.join(", ", bots.names())),
                    NamedTextColor.GRAY));
            return true;
        }
        if (sub.equals("remove")) {
            if (args.length < 2) {
                sender.sendMessage(Component.text("/spawnbot remove <name|all>", NamedTextColor.RED));
            } else if (args[1].equalsIgnoreCase("all")) {
                bots.removeAll();
                sender.sendMessage(Component.text("Alle Bots entfernt.", NamedTextColor.GREEN));
            } else if (bots.remove(args[1])) {
                sender.sendMessage(Component.text("Bot " + args[1] + " entfernt.", NamedTextColor.GREEN));
            } else {
                sender.sendMessage(Component.text("Kein Bot namens " + args[1] + ".", NamedTextColor.RED));
            }
            return true;
        }
        String name = args.length > 0 ? args[0] : nextName();
        // Players spawn the bot at their position with their skin; the console at the main world spawn.
        Player player = sender instanceof Player p ? p : null;
        org.bukkit.Location location = player != null ? player.getLocation()
                : org.bukkit.Bukkit.getWorlds().get(0).getSpawnLocation().add(0.5, 0.0, 0.5);
        try {
            Player bot = bots.spawn(name, location, player != null ? player.getPlayerProfile() : null);
            sender.sendMessage(Component.text("Bot " + bot.getName() + " gespawnt (unsterblich, AFK). Entfernen: /spawnbot remove "
                    + bot.getName(), NamedTextColor.GREEN));
        } catch (IllegalStateException failure) {
            sender.sendMessage(Component.text("Bot konnte nicht gespawnt werden: " + failure.getMessage(), NamedTextColor.RED));
        }
        return true;
    }

    private String nextName() {
        String name;
        do {
            counter++;
            name = "Bot" + counter;
        } while (bots.names().contains(name.toLowerCase(Locale.ROOT)));
        return name;
    }

    @Override
    public @NotNull List<String> tabComplete(@NotNull CommandSender sender, @NotNull String alias, @NotNull String[] args) {
        List<String> result = new ArrayList<>();
        if (args.length == 1) {
            for (String option : List.of("remove", "list")) {
                if (option.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    result.add(option);
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("remove")) {
            result.add("all");
            result.addAll(bots.names());
        }
        return result;
    }
}
