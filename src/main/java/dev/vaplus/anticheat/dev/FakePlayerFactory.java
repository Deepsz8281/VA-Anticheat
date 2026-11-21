package dev.vaplus.anticheat.dev;

import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.UUID;

/**
 * Creates real server-side players without a client (developer builds only).
 *
 * <p>The bot is a vanilla {@code ServerPlayer} placed through {@code PlayerList#placeNewPlayer}, so
 * the server, other plugins and every viewer treat it like a logged-in player: it is in the tab list,
 * takes vanilla damage (armour, enchantments, knockback) and is tracked by the entity tracker. Its
 * {@code Connection} carries a netty {@code EmbeddedChannel}; everything the server sends to the bot
 * lands in the embedded outbound queue and is released every tick ({@link #tick}).
 *
 * <p>All server internals are reached by reflection against the Mojang-mapped runtime of Paper
 * 1.20.5+ (verified with {@code javap} on Paper 1.21.4 and 1.21.8), so the plugin keeps compiling
 * against the plain 1.21.1 API. Failures surface as {@link IllegalStateException} with the missing
 * member, never as a half-spawned player. Not supported on Folia.
 */
final class FakePlayerFactory {

    /** Handle of one spawned bot. */
    static final class Handle {
        final Player player;
        final Object serverPlayer;
        final Object connection;
        final Object channel;

        Handle(Player player, Object serverPlayer, Object connection, Object channel) {
            this.player = player;
            this.serverPlayer = serverPlayer;
            this.connection = connection;
            this.channel = channel;
        }
    }

    private final Class<?> serverPlayerClass;
    private final Class<?> connectionClass;
    private final Constructor<?> serverPlayerConstructor;
    private final Constructor<?> connectionConstructor;
    private final Object serverboundFlow;
    private final Method clientInformationDefault;
    private final Method cookieCreateInitial;
    private final Method placeNewPlayer;
    private final Method removePlayer;
    private final Method doTick;
    private final Method getServer;
    private final Method getPlayerList;
    private final Field channelField;
    private final Field addressField;
    private final Constructor<?> embeddedChannelConstructor;
    private final Method releaseOutbound;
    private final Method releaseInbound;

    FakePlayerFactory() {
        try {
            Object craftServer = Bukkit.getServer();
            getServer = craftServer.getClass().getMethod("getServer");
            Object server = getServer.invoke(craftServer);
            getPlayerList = findMethod(server.getClass(), "getPlayerList", 0);
            Object playerList = getPlayerList.invoke(server);
            ClassLoader loader = server.getClass().getClassLoader();

            serverPlayerClass = Class.forName("net.minecraft.server.level.ServerPlayer", false, loader);
            connectionClass = Class.forName("net.minecraft.network.Connection", false, loader);
            Class<?> flowClass = Class.forName("net.minecraft.network.protocol.PacketFlow", false, loader);
            Class<?> infoClass = Class.forName("net.minecraft.server.level.ClientInformation", false, loader);
            Class<?> cookieClass = Class.forName("net.minecraft.server.network.CommonListenerCookie", false, loader);

            serverPlayerConstructor = findConstructor(serverPlayerClass, 4);
            connectionConstructor = connectionClass.getConstructor(flowClass);
            serverboundFlow = enumConstant(flowClass, "SERVERBOUND");
            clientInformationDefault = infoClass.getMethod("createDefault");
            cookieCreateInitial = findMethod(cookieClass, "createInitial", 2);
            placeNewPlayer = findMethod(playerList.getClass(), "placeNewPlayer", 3);
            removePlayer = playerList.getClass().getMethod("remove", serverPlayerClass);
            doTick = serverPlayerClass.getMethod("doTick");
            channelField = connectionClass.getField("channel");
            addressField = connectionClass.getField("address");

            Class<?> embedded = Class.forName("io.netty.channel.embedded.EmbeddedChannel", true, loader);
            embeddedChannelConstructor = embedded.getConstructor();
            releaseOutbound = embedded.getMethod("releaseOutbound");
            releaseInbound = embedded.getMethod("releaseInbound");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            throw new IllegalStateException("fake players are not supported on this server: " + failure, failure);
        }
    }

    /** Spawns a bot at {@code location}; must run on the server thread. */
    Handle spawn(String name, UUID uuid, Location location, PlayerProfile skin) {
        try {
            Object server = getServer.invoke(Bukkit.getServer());
            World world = location.getWorld();
            Object level = world.getClass().getMethod("getHandle").invoke(world);

            PlayerProfile profile = Bukkit.createProfile(uuid, name);
            if (skin != null) {
                profile.setProperties(skin.getProperties());
            }
            Object gameProfile = profile.getClass().getMethod("buildGameProfile").invoke(profile);

            Object information = clientInformationDefault.invoke(null);
            Object serverPlayer = serverPlayerConstructor.newInstance(server, level, gameProfile, information);

            Object connection = connectionConstructor.newInstance(serverboundFlow);
            Object channel = embeddedChannelConstructor.newInstance();
            channelField.set(connection, channel);
            addressField.set(connection, new InetSocketAddress(InetAddress.getLoopbackAddress(), 25565));

            Object cookie = cookieCreateInitial.invoke(null, gameProfile, false);
            Object playerList = getPlayerList.invoke(server);
            placeNewPlayer.invoke(playerList, connection, serverPlayer, cookie);

            Player player = (Player) serverPlayerClass.getMethod("getBukkitEntity").invoke(serverPlayer);
            player.teleport(location);
            return new Handle(player, serverPlayer, connection, channel);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            throw new IllegalStateException("could not spawn bot: " + cause, cause);
        }
    }

    /** Runs the per-tick player logic a real connection would run and drops queued packets. */
    void tick(Handle handle) {
        try {
            doTick.invoke(handle.serverPlayer);
            releaseOutbound.invoke(handle.channel);
            releaseInbound.invoke(handle.channel);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("bot tick failed: " + failure.getCause(), failure);
        }
    }

    /** Removes the bot like a disconnect (quit event, data saved). */
    void remove(Handle handle) {
        try {
            Object playerList = getPlayerList.invoke(getServer.invoke(Bukkit.getServer()));
            removePlayer.invoke(playerList, handle.serverPlayer);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not remove bot: " + failure.getCause(), failure);
        } finally {
            // The channel stays open: the quit sequence still writes to it, and a closed embedded
            // channel logs every such write. Nothing references it afterwards, so it is collected.
            try {
                releaseOutbound.invoke(handle.channel);
            } catch (ReflectiveOperationException ignored) {
                // The bot is gone either way.
            }
        }
    }

    private static Constructor<?> findConstructor(Class<?> type, int parameters) throws NoSuchMethodException {
        for (Constructor<?> constructor : type.getConstructors()) {
            if (constructor.getParameterCount() == parameters) {
                return constructor;
            }
        }
        throw new NoSuchMethodException(type.getName() + ".<init>(" + parameters + " args)");
    }

    private static Method findMethod(Class<?> type, String name, int parameters) throws NoSuchMethodException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == parameters) {
                    return method;
                }
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name + "(" + parameters + " args)");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumConstant(Class<?> type, String name) {
        return Enum.valueOf((Class<? extends Enum>) type.asSubclass(Enum.class), name);
    }
}
