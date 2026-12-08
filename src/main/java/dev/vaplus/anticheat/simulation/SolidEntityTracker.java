package dev.vaplus.anticheat.simulation;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.pipeline.OutboundTracker;
import dev.vaplus.anticheat.player.PlayerData;

/**
 * Outbound feeder of {@link SolidEntities} (same packets and wrappers as the nearby-players
 * tracker). Positions are the server's; the engine only needs to know that something is close.
 */
public final class SolidEntityTracker implements OutboundTracker {

    private final ComponentKey<SolidEntities> key;

    public SolidEntityTracker(ComponentKey<SolidEntities> key) {
        this.key = key;
    }

    @Override
    public void onSend(PlayerData player, PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            Vector3d position = packet.getPosition();
            player.component(key).spawn(packet.getEntityId(), packet.getEntityType(),
                    position.getX(), position.getY(), position.getZ());
        } else if (type == PacketType.Play.Server.SPAWN_PLAYER) {
            WrapperPlayServerSpawnPlayer packet = new WrapperPlayServerSpawnPlayer(event);
            Vector3d position = packet.getPosition();
            player.component(key).spawn(packet.getEntityId(), EntityTypes.PLAYER,
                    position.getX(), position.getY(), position.getZ());
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE) {
            WrapperPlayServerEntityRelativeMove packet = new WrapperPlayServerEntityRelativeMove(event);
            player.component(key).moveBy(packet.getEntityId(), packet.getDeltaX(), packet.getDeltaY(),
                    packet.getDeltaZ());
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION) {
            WrapperPlayServerEntityRelativeMoveAndRotation packet =
                    new WrapperPlayServerEntityRelativeMoveAndRotation(event);
            player.component(key).moveBy(packet.getEntityId(), packet.getDeltaX(), packet.getDeltaY(),
                    packet.getDeltaZ());
        } else if (type == PacketType.Play.Server.ENTITY_TELEPORT) {
            WrapperPlayServerEntityTeleport packet = new WrapperPlayServerEntityTeleport(event);
            Vector3d position = packet.getPosition();
            player.component(key).moveTo(packet.getEntityId(), position.getX(), position.getY(), position.getZ());
        } else if (type == PacketType.Play.Server.ENTITY_POSITION_SYNC) {
            WrapperPlayServerEntityPositionSync packet = new WrapperPlayServerEntityPositionSync(event);
            Vector3d position = packet.getValues().getPosition();
            player.component(key).moveTo(packet.getId(), position.getX(), position.getY(), position.getZ());
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            int[] ids = new WrapperPlayServerDestroyEntities(event).getEntityIds();
            if (ids != null) {
                SolidEntities entities = player.component(key);
                for (int id : ids) {
                    entities.remove(id);
                }
            }
        } else if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN) {
            player.component(key).clear();
        }
    }
}
