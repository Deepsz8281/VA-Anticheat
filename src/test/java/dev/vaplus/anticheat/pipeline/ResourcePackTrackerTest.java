package dev.vaplus.anticheat.pipeline;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.exception.PacketProcessException;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.configuration.server.WrapperConfigServerResourcePackSend;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientResourcePackStatus;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientResourcePackStatus.Result;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResourcePackSend;
import dev.vaplus.anticheat.check.impl.packet.PacketChecksModule;
import dev.vaplus.anticheat.player.PlayerDataRegistry;
import dev.vaplus.anticheat.testutil.FakePacketEvents;
import dev.vaplus.anticheat.testutil.TestContexts;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourcePackTrackerTest {

    private static final ServerVersion SERVER = ServerVersion.V_1_21_4;
    private static final String PACK_URL = "https://example.invalid/pack.zip";

    private final TestContexts.Harness harness = TestContexts.builder().module(new PacketChecksModule()).build();
    private final PlayerDataRegistry players = new PlayerDataRegistry(harness.context);
    private final OutboundStateListener outbound = new OutboundStateListener(harness.context, players, harness.context.setup());
    private final PacketPipeline inbound = new PacketPipeline(harness.context, players, harness.context.setup());
    private final User user = new User(null, ConnectionState.PLAY, SERVER.toClientVersion(),
            new UserProfile(UUID.randomUUID(), "Steve"));

    @BeforeAll
    static void installPacketApi() {
        FakePacketEvents.install(SERVER);
    }

    @AfterAll
    static void uninstallPacketApi() {
        FakePacketEvents.uninstall();
    }

    @Test
    void cancelledOfferDoesNotCountButRealPlayOfferCanBeJudged() throws PacketProcessException {
        send(PacketType.Login.Server.LOGIN_SUCCESS, null, false);
        join();
        playOffer(true);
        replyPair();
        assertEquals(0, harness.alerts.alerts().size());

        playOffer(false);
        replyPair();
        assertEquals(1, harness.alerts.alerts().size());
        assertTrue(harness.alerts.alerts().getFirst().details().startsWith("signal=pack-spoof"));
    }

    @Test
    void configurationPackIdStaysKnownAfterJoin() throws PacketProcessException {
        send(PacketType.Login.Server.LOGIN_SUCCESS, null, false);
        send(PacketType.Configuration.Server.RESOURCE_PACK_SEND,
                new WrapperConfigServerResourcePackSend(user.getUUID(), PACK_URL, "", false, null), false);
        join();
        playOffer(false);
        replyPair(); // this UUID really was offered, just not in play
        assertEquals(0, harness.alerts.alerts().size());
    }

    @Test
    void joinWithoutObservedLoginCannotBeJudged() throws PacketProcessException {
        join();
        playOffer(false);
        replyPair();
        assertEquals(0, harness.alerts.alerts().size());
    }

    @Test
    void translatedProtocolsAreNotJudged() throws PacketProcessException {
        user.setClientVersion(ClientVersion.V_1_21);
        send(PacketType.Login.Server.LOGIN_SUCCESS, null, false);
        join();
        playOffer(false);
        replyPair();
        assertEquals(0, harness.alerts.alerts().size());
    }

    private void join() throws PacketProcessException {
        players.getOrCreate(user); // the LOW listener creates player data before MONITOR
        send(PacketType.Play.Server.JOIN_GAME, null, false);
    }

    private void playOffer(boolean cancelled) throws PacketProcessException {
        send(PacketType.Play.Server.RESOURCE_PACK_SEND,
                new WrapperPlayServerResourcePackSend(UUID.randomUUID(), PACK_URL, "", false, null), cancelled);
    }

    private void send(PacketTypeCommon type, PacketWrapper<?> wrapper, boolean cancelled) throws PacketProcessException {
        PacketSendEvent event = new SendEvent(type, user);
        event.setLastUsedWrapper(wrapper);
        event.setCancelled(cancelled);
        outbound.onPacketSend(event);
    }

    private void replyPair() throws PacketProcessException {
        reply(Result.ACCEPTED);
        reply(Result.SUCCESSFULLY_LOADED);
    }

    private void reply(Result status) throws PacketProcessException {
        PacketReceiveEvent event = new ReceiveEvent(user);
        event.setLastUsedWrapper(new WrapperPlayClientResourcePackStatus(user.getUUID(), status));
        inbound.onPacketReceive(event);
    }

    private static final class SendEvent extends PacketSendEvent {
        SendEvent(PacketTypeCommon type, User user) throws PacketProcessException {
            super(0, type, SERVER, null, user, null, null);
        }
    }

    private static final class ReceiveEvent extends PacketReceiveEvent {
        ReceiveEvent(User user) throws PacketProcessException {
            super(0, PacketType.Play.Client.RESOURCE_PACK_STATUS, SERVER, null, user, null, null);
        }
    }
}
