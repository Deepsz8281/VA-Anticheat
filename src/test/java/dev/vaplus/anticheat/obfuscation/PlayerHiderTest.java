package dev.vaplus.anticheat.obfuscation;

import com.github.retrooper.packetevents.protocol.player.GameMode;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.impl.world.EspCheck;
import dev.vaplus.anticheat.check.impl.world.NearbyPlayers;
import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.testutil.TestContexts.Harness;
import dev.vaplus.anticheat.world.mirror.BlockPos;
import dev.vaplus.anticheat.world.mirror.BlockStateResolver;
import dev.vaplus.anticheat.world.mirror.VanillaBlocks;
import dev.vaplus.anticheat.world.mirror.WorldMirror;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PlayerHider (anti-ESP: players out of sight are parked far away)")
class PlayerHiderTest {

    private static final int TARGET = 42;
    private static final double TARGET_Y = 64.0;

    record Move(int id, double x, double y, double z) {
    }

    private record Fixture(Harness harness, PlayerData viewer, NearbyPlayers nearby, WorldMirror world,
                           PlayerHider hider, PlayerHiderState state, List<Move> moves) {

        void tick(int ticks) {
            for (int i = 0; i < ticks; i++) {
                viewer.onClientTick();
            }
        }

        void spawn(double z) {
            nearby.spawn(TARGET, 0.5, TARGET_Y, z);
            hider.onPlayerSpawn(viewer, TARGET, 0.0f, 0.0f);
        }
    }

    private static Fixture fixture() {
        SimulationModule simulation = new SimulationModule(BlockStateResolver.NONE);
        VisibilityChecksModule visibility = new VisibilityChecksModule(simulation);
        List<Move> moves = new ArrayList<>();
        AntiEspModule antiEsp = new AntiEspModule(simulation, visibility,
                (viewer, id, x, y, z, yaw, pitch, onGround) -> moves.add(new Move(id, x, y, z)),
                viewer -> true, name -> -1, ContainerHider.PACKET_SENDER);
        Harness harness = TestContexts.builder().module(simulation).module(visibility).module(antiEsp).build();
        PlayerData viewer = harness.newPlayer();
        viewer.movement().applyPosition(0.5, 64.0, 0.5);
        WorldMirror world = viewer.component(simulation.worldMirrorKey());
        // Known air around the corridor, so sight is decided by the blocks the tests place.
        for (int x = -8; x <= 8; x++) {
            for (int y = 58; y <= 74; y++) {
                for (int z = -8; z <= 34; z++) {
                    world.setBlock(new BlockPos(x, y, z), VanillaBlocks.AIR);
                }
            }
        }
        return new Fixture(harness, viewer, viewer.component(visibility.nearbyKey()), world,
                antiEsp.playerHider(), viewer.component(antiEsp.playersKey()), moves);
    }

    private static void wall(WorldMirror world, int z, boolean solid) {
        for (int x = -8; x <= 8; x++) {
            for (int y = 58; y <= 74; y++) {
                world.setBlock(new BlockPos(x, y, z), solid ? VanillaBlocks.STONE : VanillaBlocks.AIR);
            }
        }
    }

    @Test
    @DisplayName("a player spawned behind a wall is spawned hidden, its movement is withheld")
    void spawnBehindWall() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);

        assertTrue(f.state().hidden(TARGET));
        assertTrue(f.hider().onMove(f.viewer(), TARGET, false, 0.0f, 0.0f, true), "moves are withheld");
        f.tick(10);
        assertTrue(f.state().hidden(TARGET));
        assertEquals(List.of(), f.moves(), "spawned at the fake point directly, nothing else sent");
    }

    @Test
    @DisplayName("the wall disappears: the player is put back at its real position")
    void revealWhenVisible() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        wall(f.world(), 10, false);
        f.tick(2);

        assertFalse(f.state().hidden(TARGET));
        assertEquals(List.of(new Move(TARGET, 0.5, TARGET_Y, 20.5)), f.moves());
        assertFalse(f.hider().onMove(f.viewer(), TARGET, false, 0.0f, 0.0f, true));
    }

    @Test
    @DisplayName("a visible player is never touched")
    void visibleStays() {
        Fixture f = fixture();
        f.spawn(20.5);
        f.tick(40);

        assertFalse(f.state().hidden(TARGET));
        assertEquals(List.of(), f.moves());
    }

    @Test
    @DisplayName("a player that walks behind a wall is hidden only after hide-delay-ticks")
    void hideDelay() {
        Fixture f = fixture();
        f.spawn(20.5);
        wall(f.world(), 10, true);
        f.tick(8);
        assertFalse(f.state().hidden(TARGET), "out of sight for less than 10 ticks");
        f.tick(4);
        assertTrue(f.state().hidden(TARGET));
        assertEquals(1, f.moves().size());
        assertEquals(0.5 + PlayerHider.FAKE_OFFSET, f.moves().get(0).x());
    }

    @Test
    @DisplayName("close players are never hidden, even behind a wall")
    void closeStaysVisible() {
        Fixture f = fixture();
        wall(f.world(), 3, true);
        f.spawn(6.5);
        f.tick(30);

        assertFalse(f.state().hidden(TARGET));
    }

    @Test
    @DisplayName("unmirrored blocks count as see-through")
    void unknownWorldStaysVisible() {
        Fixture f = fixture();
        f.world().clear();
        f.spawn(20.5);
        f.tick(30);

        assertFalse(f.state().hidden(TARGET));
    }

    @Test
    @DisplayName("glowing players are shown at once (vanilla draws their outline through walls)")
    void glowingIsRevealed() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        f.hider().onGlowing(f.viewer(), TARGET, true);

        assertFalse(f.state().hidden(TARGET));
        f.tick(30);
        assertFalse(f.state().hidden(TARGET));
    }

    @Test
    @DisplayName("riders are shown at once (the client places passengers with their vehicle)")
    void riderIsRevealed() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        f.hider().onPassengers(f.viewer(), 99, new int[]{TARGET});

        assertFalse(f.state().hidden(TARGET));
        f.tick(30);
        assertFalse(f.state().hidden(TARGET));
    }

    @Test
    @DisplayName("a spectator viewer sees everyone")
    void spectatorSeesAll() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        f.viewer().abilities().applyGameMode(GameMode.SPECTATOR);
        f.tick(1);

        assertFalse(f.state().hidden(TARGET));
        assertEquals(1, f.moves().size());
    }

    @Test
    @DisplayName("hide-players: false reveals everything and hides nothing")
    void disabled() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        f.harness().applySettings(f.viewer(), d -> {
            CheckSettings base = CheckSettings.of(d.defaults(), List.of());
            if (d != EspCheck.DESCRIPTOR) {
                return base;
            }
            return new CheckSettings(base.enabled(), base.bufferLimit(), base.bufferDecay(), base.bufferMax(),
                    base.vlDecayPerMinute(), base.alertVl(), base.setbackVl(), base.actions(),
                    new CheckOptions(Map.of("hide-players", false)));
        });
        f.tick(1);
        assertFalse(f.state().hidden(TARGET));

        f.nearby().spawn(TARGET + 1, 0.5, TARGET_Y, 25.5);
        assertFalse(f.hider().onPlayerSpawn(f.viewer(), TARGET + 1, 0.0f, 0.0f));
    }

    @Test
    @DisplayName("a destroyed player is forgotten")
    void destroyForgets() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        f.hider().onDestroy(f.viewer(), TARGET);
        f.nearby().remove(TARGET);
        f.tick(10);

        assertEquals(0, f.state().hiddenCount());
        assertEquals(List.of(), f.moves());
    }

    @Test
    @DisplayName("bypass: riding a vehicle does not switch hiding off, the vehicle is the eye")
    void ridingViewerStillHides() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.nearby().spawn(500, 0.5, 64.0, 0.5, false, 1.375, 0.5625);
        f.viewer().vehicle().mount(500);
        f.spawn(20.5);
        f.tick(10);

        assertTrue(f.state().hidden(TARGET));
        wall(f.world(), 10, false);
        f.tick(2);
        assertFalse(f.state().hidden(TARGET));
    }

    @Test
    @DisplayName("riding an entity the viewer was never sent: everything is shown (no guessing)")
    void unknownVehicleReveals() {
        Fixture f = fixture();
        wall(f.world(), 10, true);
        f.spawn(20.5);
        assertTrue(f.state().hidden(TARGET));
        f.viewer().vehicle().mount(777);
        f.tick(2);
        assertFalse(f.state().hidden(TARGET));
    }
}
