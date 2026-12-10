package dev.vaplus.anticheat.pipeline;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.configuration.server.WrapperConfigServerResourcePackSend;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResourcePackSend;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ResourcePackHistory;
import dev.vaplus.anticheat.util.TimeSource;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** MONITOR outbound observer. Keep pre-join offers separate until player data exists. */
final class ResourcePackTracker {

    private final Map<User, ResourcePackHistory> preJoin = new ConcurrentHashMap<>();
    private final TimeSource time;

    ResourcePackTracker(TimeSource time) {
        this.time = time;
    }

    void onSend(PlayerData player, PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type != PacketType.Login.Server.LOGIN_SUCCESS && type != PacketType.Play.Server.JOIN_GAME
                && type != PacketType.Configuration.Server.RESOURCE_PACK_SEND
                && type != PacketType.Play.Server.RESOURCE_PACK_SEND) {
            return;
        }
        User user = event.getUser();
        if (user == null || event.isCancelled()) {
            return;
        }
        if (type == PacketType.Login.Server.LOGIN_SUCCESS) {
            if (event.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_20_3)) {
                preJoin.put(user, new ResourcePackHistory());
            }
            return;
        }
        if (type == PacketType.Play.Server.JOIN_GAME) {
            ResourcePackHistory history = preJoin.remove(user);
            if (history != null && player != null) {
                player.resourcePackHistory(history);
            }
            return;
        }

        ResourcePackHistory history = preJoin.get(user);
        if (history == null && player != null) {
            history = player.resourcePackHistory();
        }
        if (history == null) {
            return;
        }
        try {
            boolean inPlay = type == PacketType.Play.Server.RESOURCE_PACK_SEND;
            var packId = inPlay ? new WrapperPlayServerResourcePackSend(event).getPackId()
                    : new WrapperConfigServerResourcePackSend(event).getPackId();
            history.offer(packId, inPlay, time.nanoTime());
        } catch (RuntimeException | LinkageError error) {
            history.invalidate();
        }
    }

    void onDisconnect(User user) {
        if (user != null) {
            preJoin.remove(user);
        }
    }
}
