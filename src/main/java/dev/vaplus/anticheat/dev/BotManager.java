package dev.vaplus.anticheat.dev;

import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Developer test bots: AFK standing, immortal players that still take damage.
 *
 * <p>Every hit goes through vanilla damage (hurt animation, sound, knockback, armour) and lowers the
 * health. A hit that would kill instead refills the health first, so the bot never dies; after
 * {@link #REGEN_DELAY_TICKS} without damage it heals back to full. Hunger is disabled. If something
 * kills it anyway ({@code /kill}), the death is cancelled and the health restored.
 *
 * <p>Bots are ignored by the anticheat itself ({@link #isBot}); they only exist as targets.
 * Server thread only (Paper/Purpur; Folia is not supported).
 */
public final class BotManager implements Listener {

    static final int REGEN_DELAY_TICKS = 60;
    static final int MAX_BOTS = 20;

    private static final Set<UUID> BOT_IDS = ConcurrentHashMap.newKeySet();

    private final Plugin plugin;
    private final Map<String, Bot> bots = new LinkedHashMap<>();
    private FakePlayerFactory factory;
    private BukkitTask task;

    private static final class Bot {
        final FakePlayerFactory.Handle handle;
        final Location home;
        int ticksSinceDamage = Integer.MAX_VALUE / 2;

        Bot(FakePlayerFactory.Handle handle, Location home) {
            this.handle = handle;
            this.home = home;
        }
    }

    public BotManager(Plugin plugin) {
        this.plugin = plugin;
    }

    /** Whether the player is a developer test bot (thread safe). */
    public static boolean isBot(UUID id) {
        return id != null && BOT_IDS.contains(id);
    }

    public Collection<String> names() {
        return Collections.unmodifiableCollection(new ArrayList<>(bots.keySet()));
    }

    /**
     * Spawns a bot.
     *
     * @throws IllegalStateException with a user-facing reason
     */
    public Player spawn(String name, Location location, PlayerProfile skin) {
        if (!name.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IllegalStateException("Name muss 1-16 Zeichen aus A-Z, 0-9 und _ sein");
        }
        String key = name.toLowerCase(Locale.ROOT);
        if (bots.containsKey(key)) {
            throw new IllegalStateException("Bot " + name + " existiert schon");
        }
        if (Bukkit.getPlayerExact(name) != null) {
            throw new IllegalStateException("Ein Spieler namens " + name + " ist online");
        }
        if (bots.size() >= MAX_BOTS) {
            throw new IllegalStateException("Maximal " + MAX_BOTS + " Bots");
        }
        if (factory == null) {
            factory = new FakePlayerFactory();
        }
        UUID uuid = UUID.nameUUIDFromBytes(("VAPlusBot:" + key).getBytes(StandardCharsets.UTF_8));
        BOT_IDS.add(uuid);
        FakePlayerFactory.Handle handle;
        try {
            handle = factory.spawn(name, uuid, location, skin);
        } catch (RuntimeException failure) {
            BOT_IDS.remove(uuid);
            throw failure;
        }
        Player player = handle.player;
        player.setGameMode(GameMode.SURVIVAL);
        player.setInvulnerable(false);
        heal(player);
        bots.put(key, new Bot(handle, location.clone()));
        if (task == null) {
            task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        }
        return player;
    }

    /** @return {@code false} if no bot has that name */
    public boolean remove(String name) {
        Bot bot = bots.remove(name.toLowerCase(Locale.ROOT));
        if (bot == null) {
            return false;
        }
        despawn(bot);
        stopIfIdle();
        return true;
    }

    public void removeAll() {
        for (Bot bot : new ArrayList<>(bots.values())) {
            despawn(bot);
        }
        bots.clear();
        stopIfIdle();
    }

    private void despawn(Bot bot) {
        try {
            factory.remove(bot.handle);
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not remove bot " + bot.handle.player.getName(), failure);
        } finally {
            BOT_IDS.remove(bot.handle.player.getUniqueId());
        }
    }

    private void stopIfIdle() {
        if (bots.isEmpty() && task != null) {
            task.cancel();
            task = null;
        }
    }

    private void tick() {
        for (Map.Entry<String, Bot> entry : new ArrayList<>(bots.entrySet())) {
            Bot bot = entry.getValue();
            Player player = bot.handle.player;
            if (!player.isOnline()) {
                // Kicked or removed by something else.
                bots.remove(entry.getKey());
                BOT_IDS.remove(player.getUniqueId());
                continue;
            }
            try {
                factory.tick(bot.handle);
            } catch (RuntimeException failure) {
                plugin.getLogger().log(Level.WARNING, "Bot " + player.getName() + " tick failed, removing it", failure);
                bots.remove(entry.getKey());
                despawn(bot);
                continue;
            }
            if (bot.ticksSinceDamage < Integer.MAX_VALUE / 2) {
                bot.ticksSinceDamage++;
            }
            if (bot.ticksSinceDamage == REGEN_DELAY_TICKS) {
                heal(player);
            }
            if (player.getLocation().getY() < player.getWorld().getMinHeight() - 32) {
                player.teleport(bot.home);
                heal(player);
            }
        }
        stopIfIdle();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player) || !isBot(player.getUniqueId())) {
            return;
        }
        Bot bot = bots.get(player.getName().toLowerCase(Locale.ROOT));
        if (bot != null) {
            bot.ticksSinceDamage = 0;
        }
        double max = maxHealth(player);
        if (event.getFinalDamage() >= max) {
            // Still a hit (animation, knockback), just never a lethal one.
            event.setDamage(Math.max(0.0, max - 1.0));
        }
        if (player.getHealth() - event.getFinalDamage() < 1.0) {
            player.setHealth(max);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (!isBot(player.getUniqueId())) {
            return;
        }
        event.setCancelled(true);
        event.deathMessage(null);
        Bot bot = bots.get(player.getName().toLowerCase(Locale.ROOT));
        if (bot != null) {
            // Heal in two ticks through the regular regen path (not while the death is still processed).
            bot.ticksSinceDamage = REGEN_DELAY_TICKS - 2;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && isBot(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    private static void heal(Player player) {
        if (player.isDead()) {
            return;
        }
        player.setHealth(maxHealth(player));
        player.setFoodLevel(20);
        player.setSaturation(5.0f);
        player.setFireTicks(0);
    }

    @SuppressWarnings("deprecation")
    private static double maxHealth(Player player) {
        // getMaxHealth() is stable across 1.21.x; the attribute constant was renamed in 1.21.3.
        return player.getMaxHealth();
    }
}
