package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.exception.PacketProcessException;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.protocol.score.ScoreFormat;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateScore;
import dev.vaplus.anticheat.pipeline.OutboundStateListener;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.PlayerDataRegistry;
import dev.vaplus.anticheat.testutil.Configs;
import dev.vaplus.anticheat.testutil.FakePacketEvents;
import dev.vaplus.anticheat.testutil.TestContexts;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective.ObjectiveMode.*;
import static com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective.RenderType.*;
import static org.junit.jupiter.api.Assertions.*;

class HealthIndicatorObfuscatorTest {

    private static final ServerVersion SERVER = ServerVersion.V_1_21_5;
    private static final int SELF = 1;
    private static final int TARGET = 2;
    private HealthIndicatorModule module;
    private TestContexts.Harness harness;
    private PlayerData player;
    private User user;
    private HealthIndicatorState state;

    @BeforeAll
    static void install() {
        FakePacketEvents.install(SERVER);
    }

    @AfterAll
    static void uninstall() {
        FakePacketEvents.uninstall();
    }

    @BeforeEach
    void setup() {
        module = new HealthIndicatorModule(HealthIndicatorSpoofer.Indexes.forServer(SERVER));
        harness = TestContexts.builder().module(module).build();
        player = harness.newPlayer();
        user = new User(null, ConnectionState.PLAY, SERVER.toClientVersion(),
                new UserProfile(player.uuid(), player.name()));
        user.setEntityId(SELF);
        state = player.component(module.stateKey());
        settings("health:\n  randomize: false\n");
    }

    private void settings(String yaml) {
        module.update(HealthIndicatorSettings.parse(Configs.fromString(yaml), new java.util.ArrayList<>()));
    }

    private PacketSendEvent event(PacketTypeCommon type, PacketWrapper<?> wrapper) throws PacketProcessException {
        PacketSendEvent event = new SendEvent(type, user);
        event.setLastUsedWrapper(wrapper);
        event.markForReEncode(false);
        return event;
    }

    private PacketSendEvent send(PacketTypeCommon type, PacketWrapper<?> wrapper) throws PacketProcessException {
        PacketSendEvent event = event(type, wrapper);
        module.obfuscator().onSend(player, event);
        return event;
    }

    private void spawn(int id, EntityType type) throws PacketProcessException {
        send(PacketType.Play.Server.SPAWN_ENTITY, new WrapperPlayServerSpawnEntity(id, Optional.empty(), type,
                new Vector3d(0, 64, 0), 0, 0, 0, 0, Optional.empty()));
    }

    private WrapperPlayServerEntityMetadata metadata(int id, float health) {
        return new WrapperPlayServerEntityMetadata(id, List.of(new EntityData<>(9, EntityDataTypes.FLOAT, health)));
    }

    private float health(WrapperPlayServerEntityMetadata packet) {
        return (Float) packet.getEntityMetadata().getFirst().getValue();
    }

    private void objective(String name, WrapperPlayServerScoreboardObjective.ObjectiveMode mode,
                           WrapperPlayServerScoreboardObjective.RenderType render) throws PacketProcessException {
        send(PacketType.Play.Server.SCOREBOARD_OBJECTIVE,
                new WrapperPlayServerScoreboardObjective(name, mode, Component.text(name), render));
    }

    private WrapperPlayServerUpdateScore score(String entity, String objective, int value) {
        return new WrapperPlayServerUpdateScore(entity, WrapperPlayServerUpdateScore.Action.CREATE_OR_UPDATE_ITEM,
                objective, Optional.of(value));
    }

    @Test
    void spawnedPlayerGetsFakeHealthAndReencoding() throws Exception {
        spawn(TARGET, EntityTypes.PLAYER);
        var packet = metadata(TARGET, 7.5f);
        assertTrue(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        assertEquals(20.0f, health(packet));
        assertEquals(7.5f, state.realHealth(TARGET));
        assertEquals(0, harness.violationLog.trackedPlayers());
    }

    @Test
    void ownEntityAlwaysKeepsRealHealthAndAbsorption() throws Exception {
        spawn(SELF, EntityTypes.PLAYER);
        var packet = new WrapperPlayServerEntityMetadata(SELF, List.of(
                new EntityData<>(9, EntityDataTypes.FLOAT, 7.5f),
                new EntityData<>(15, EntityDataTypes.FLOAT, 4.0f)));
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        assertEquals(7.5f, health(packet));
        assertEquals(4.0f, packet.getEntityMetadata().get(1).getValue());
    }

    @Test
    void unknownAndNonlivingEntitiesAreNotModified() throws Exception {
        var unknown = metadata(TARGET, 5.0f);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, unknown).needsReEncode());
        spawn(TARGET, EntityTypes.INTERACTION);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, unknown).needsReEncode());
        assertEquals(5.0f, health(unknown));
    }

    @Test
    void playersOnlyLeavesMobsUnchanged() throws Exception {
        settings("players-only: true\nhealth:\n  randomize: false\n");
        spawn(TARGET, EntityTypes.ZOMBIE);
        var packet = metadata(TARGET, 5.0f);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        assertEquals(5.0f, health(packet));
    }

    @Test
    void wolvesAndBossesKeepVanillaMetadata() throws Exception {
        for (EntityType type : List.of(EntityTypes.WOLF, EntityTypes.WITHER, EntityTypes.ENDER_DRAGON)) {
            spawn(TARGET, type);
            var packet = metadata(TARGET, 5.0f);
            assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        }
    }

    @Test
    void zeroHealthStillAllowsDeathAnimation() throws Exception {
        spawn(TARGET, EntityTypes.PLAYER);
        var packet = metadata(TARGET, 0.0f);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        assertEquals(0.0f, health(packet));
    }

    @Test
    void metadataEntriesRetainedByEarlierTrackersStayReal() throws Exception {
        spawn(TARGET, EntityTypes.PLAYER);
        EntityData<Float> original = new EntityData<>(9, EntityDataTypes.FLOAT, 7.5f);
        var packet = new WrapperPlayServerEntityMetadata(TARGET, List.of(original));
        send(PacketType.Play.Server.ENTITY_METADATA, packet);
        assertEquals(7.5f, original.getValue());
        assertNotSame(original, packet.getEntityMetadata().getFirst());
    }

    @Test
    void disabledTrackingAllowsEnablingWithoutRespawning() throws Exception {
        module.update(HealthIndicatorSettings.disabled());
        spawn(TARGET, EntityTypes.PLAYER);
        var packet = metadata(TARGET, 5.0f);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        settings("health:\n  randomize: false\n  spoof-value: 12\n");
        assertTrue(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        assertEquals(12.0f, health(packet));
    }

    @Test
    void dedicatedBypassDoesNotDisableEntityTracking() throws Exception {
        player.updateHealthIndicatorBypass(true);
        spawn(TARGET, EntityTypes.PLAYER);
        var packet = metadata(TARGET, 5.0f);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
        player.updateHealthIndicatorBypass(false);
        assertTrue(send(PacketType.Play.Server.ENTITY_METADATA, packet).needsReEncode());
    }

    @Test
    void detectionBypassDoesNotRevealHealth() throws Exception {
        player.updateBypass(true);
        spawn(TARGET, EntityTypes.PLAYER);
        assertTrue(send(PacketType.Play.Server.ENTITY_METADATA, metadata(TARGET, 5.0f)).needsReEncode());
    }

    @Test
    void cancelledPacketsDoNotTrackSpawnsOrModifyData() throws Exception {
        var packet = new WrapperPlayServerSpawnEntity(TARGET, Optional.empty(), EntityTypes.PLAYER,
                new Vector3d(0, 64, 0), 0, 0, 0, 0, Optional.empty());
        var cancelled = event(PacketType.Play.Server.SPAWN_ENTITY, packet);
        cancelled.setCancelled(true);
        module.obfuscator().onSend(player, cancelled);
        assertNull(state.type(TARGET));
        spawn(TARGET, EntityTypes.PLAYER);
        var data = metadata(TARGET, 5.0f);
        cancelled = event(PacketType.Play.Server.ENTITY_METADATA, data);
        cancelled.setCancelled(true);
        module.obfuscator().onSend(player, cancelled);
        assertEquals(5.0f, health(data));
        assertFalse(cancelled.needsReEncode());
    }

    @Test
    void destroyAndReusedIdCannotKeepOldPlayerClassification() throws Exception {
        spawn(TARGET, EntityTypes.PLAYER);
        send(PacketType.Play.Server.DESTROY_ENTITIES, new WrapperPlayServerDestroyEntities(TARGET));
        assertNull(state.type(TARGET));
        spawn(TARGET, EntityTypes.INTERACTION);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, metadata(TARGET, 5.0f)).needsReEncode());
    }

    @Test
    void respawnClearsEntitiesButPreservesScoreboardTracking() throws Exception {
        spawn(TARGET, EntityTypes.PLAYER);
        objective("hp", CREATE, HEARTS);
        send(PacketType.Play.Server.RESPAWN, null);
        assertEquals(0, state.trackedEntities());
        assertTrue(state.isHeartObjective("hp"));
        // Latency-compensated check resets must not discard newly sent entities either.
        spawn(TARGET, EntityTypes.PLAYER);
        player.checks().resetAll();
        assertEquals(EntityTypes.PLAYER, state.type(TARGET));
    }

    @Test
    void newJoinClearsOldObjectiveNames() throws Exception {
        objective("hp", CREATE, HEARTS);
        send(PacketType.Play.Server.JOIN_GAME, null);
        assertFalse(state.isHeartObjective("hp"));
    }

    @Test
    void heartObjectiveCreateUpdateAndRemoveAreTracked() throws Exception {
        objective("hp", CREATE, HEARTS);
        var packet = score("Alex", "hp", 7);
        assertTrue(send(PacketType.Play.Server.UPDATE_SCORE, packet).needsReEncode());
        assertEquals(Optional.of(-1), packet.getValue());
        objective("hp", UPDATE, INTEGER);
        assertFalse(send(PacketType.Play.Server.UPDATE_SCORE, score("Alex", "hp", 7)).needsReEncode());
        objective("hp", UPDATE, HEARTS);
        objective("hp", REMOVE, HEARTS);
        assertFalse(send(PacketType.Play.Server.UPDATE_SCORE, score("Alex", "hp", 7)).needsReEncode());
    }

    @Test
    void configuredIntegerHealthObjectivesAreAlsoProtected() throws Exception {
        settings("scoreboard-objectives: [health]\n");
        objective("health", CREATE, INTEGER);
        var packet = score("Alex", "health", 7);
        assertTrue(send(PacketType.Play.Server.UPDATE_SCORE, packet).needsReEncode());
        assertEquals(Optional.of(-1), packet.getValue());
    }

    @Test
    void ownScoresAndUnrelatedObjectivesRemainReal() throws Exception {
        objective("hp", CREATE, HEARTS);
        var own = score(player.name(), "hp", 7);
        var kills = score("Alex", "kills", 12);
        assertFalse(send(PacketType.Play.Server.UPDATE_SCORE, own).needsReEncode());
        assertFalse(send(PacketType.Play.Server.UPDATE_SCORE, kills).needsReEncode());
        assertEquals(Optional.of(7), own.getValue());
        assertEquals(Optional.of(12), kills.getValue());
    }

    @Test
    void scoreRemovalIsNeverConvertedToAnUpdate() throws Exception {
        objective("hp", CREATE, HEARTS);
        var packet = new WrapperPlayServerUpdateScore("Alex", WrapperPlayServerUpdateScore.Action.REMOVE_ITEM,
                "hp", Optional.empty());
        assertFalse(send(PacketType.Play.Server.UPDATE_SCORE, packet).needsReEncode());
        assertEquals(Optional.empty(), packet.getValue());
    }

    @Test
    void formattedScoreCannotLeakHealthThroughComponents() throws Exception {
        var objective = new WrapperPlayServerScoreboardObjective("hp", CREATE, Component.text("Health"), HEARTS,
                ScoreFormat.fixedScore(Component.text("7 HP")));
        assertTrue(send(PacketType.Play.Server.SCOREBOARD_OBJECTIVE, objective).needsReEncode());
        assertNull(objective.getScoreFormat());
        var packet = score("Alex", "hp", -1);
        packet.setEntityDisplayName(Component.text("Alex: 7 HP"));
        packet.setScoreFormat(ScoreFormat.fixedScore(Component.text("7 HP")));
        assertTrue(send(PacketType.Play.Server.UPDATE_SCORE, packet).needsReEncode());
        assertNull(packet.getEntityDisplayName());
        assertNull(packet.getScoreFormat());
    }

    @Test
    void objectivesAreTrackedWhileScoreboardProtectionIsDisabled() throws Exception {
        settings("hearts-scoreboard: false\n");
        objective("hp", CREATE, HEARTS);
        assertFalse(send(PacketType.Play.Server.UPDATE_SCORE, score("Alex", "hp", 7)).needsReEncode());
        settings("hearts-scoreboard: true\n");
        assertTrue(send(PacketType.Play.Server.UPDATE_SCORE, score("Alex", "hp", 7)).needsReEncode());
    }

    @Test
    void riderGetsRealMountHealthAndDismountResynchronizes() throws Exception {
        spawn(TARGET, EntityTypes.HORSE);
        send(PacketType.Play.Server.ENTITY_METADATA, metadata(TARGET, 7.0f));
        var mount = send(PacketType.Play.Server.SET_PASSENGERS,
                new WrapperPlayServerSetPassengers(TARGET, new int[]{SELF}));
        assertEquals(TARGET, state.vehicle());
        assertEquals(1, mount.getTasksAfterSend().size());
        mount.getTasksAfterSend().forEach(Runnable::run);
        assertEquals(7.0f, health((WrapperPlayServerEntityMetadata) harness.lastTransport().sent().getFirst()));
        var real = metadata(TARGET, 6.0f);
        assertFalse(send(PacketType.Play.Server.ENTITY_METADATA, real).needsReEncode());
        var dismount = send(PacketType.Play.Server.SET_PASSENGERS,
                new WrapperPlayServerSetPassengers(TARGET, new int[0]));
        assertEquals(HealthIndicatorState.NO_VEHICLE, state.vehicle());
        assertEquals(1, dismount.getTasksAfterSend().size());
        dismount.getTasksAfterSend().forEach(Runnable::run);
        var update = (WrapperPlayServerEntityMetadata) harness.lastTransport().sent().getLast();
        assertEquals(6.0f, health(update));
        // The real transport re-enters the outbound pipeline, which now obfuscates the mount.
        send(PacketType.Play.Server.ENTITY_METADATA, update);
        assertEquals(20.0f, health(update));
    }

    @Test
    void monitorListenerActuallyExecutesModuleAndSkipsCancelledPackets() throws Exception {
        var players = new PlayerDataRegistry(harness.context);
        var registered = players.getOrCreate(user);
        var listener = new OutboundStateListener(harness.context, players, harness.context.setup());
        var registeredState = registered.component(module.stateKey());
        var packet = new WrapperPlayServerSpawnEntity(TARGET, Optional.empty(), EntityTypes.PLAYER,
                new Vector3d(0, 64, 0), 0, 0, 0, 0, Optional.empty());
        var event = event(PacketType.Play.Server.SPAWN_ENTITY, packet);
        event.setCancelled(true);
        listener.onPacketSend(event);
        assertNull(registeredState.type(TARGET));
        event.setCancelled(false);
        listener.onPacketSend(event);
        var data = metadata(TARGET, 7.0f);
        event = event(PacketType.Play.Server.ENTITY_METADATA, data);
        listener.onPacketSend(event);
        assertEquals(20.0f, health(data));
        assertTrue(event.needsReEncode());
        assertTrue(harness.logs.records().isEmpty());
    }

    private static final class SendEvent extends PacketSendEvent {
        SendEvent(PacketTypeCommon type, User user) throws PacketProcessException {
            super(0, type, SERVER, null, user, null, null);
        }
    }
}
