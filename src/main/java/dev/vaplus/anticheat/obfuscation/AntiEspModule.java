package dev.vaplus.anticheat.obfuscation;

import dev.vaplus.anticheat.check.impl.world.VisibilityChecksModule;
import dev.vaplus.anticheat.module.AnticheatModule;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.module.ModuleContext;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.simulation.SimulationModule;

import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Anti-ESP / anti-freecam prevention: {@link PlayerHider} (players out of sight are parked far away)
 * and {@link ContainerHider} (roofed containers are sent as a fake block until they could be seen).
 *
 * <p>Install after every module whose trackers read entity movement or blocks (it withholds
 * packets, and later trackers skip withheld ones), but before {@link HealthIndicatorModule}.
 * Options live in the {@code esp} (players) and {@code xray} (containers) check sections.
 */
public final class AntiEspModule implements AnticheatModule {

    private final SimulationModule simulation;
    private final VisibilityChecksModule visibility;
    private final PlayerHider.EntityMover mover;
    private final Predicate<PlayerData> supported;
    private final ToIntFunction<String> stateIds;
    private final ContainerHider.BlockSender sender;
    private ComponentKey<PlayerHiderState> playersKey;
    private ComponentKey<ContainerHiderState> containersKey;
    private PlayerHider playerHider;
    private ContainerHider containerHider;

    public AntiEspModule(SimulationModule simulation, VisibilityChecksModule visibility) {
        this(simulation, visibility, PlayerHider.PACKET_MOVER, PlayerHider.VERSION_SUPPORTED,
                AntiEspModule::serverStateId, ContainerHider.PACKET_SENDER);
    }

    /** Tests: packets, version gate and block ids are supplied instead of going through PacketEvents. */
    public AntiEspModule(SimulationModule simulation, VisibilityChecksModule visibility,
                         PlayerHider.EntityMover mover, Predicate<PlayerData> supported,
                         ToIntFunction<String> stateIds, ContainerHider.BlockSender sender) {
        this.simulation = Objects.requireNonNull(simulation, "simulation");
        this.visibility = Objects.requireNonNull(visibility, "visibility");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.supported = Objects.requireNonNull(supported, "supported");
        this.stateIds = Objects.requireNonNull(stateIds, "stateIds");
        this.sender = Objects.requireNonNull(sender, "sender");
    }

    private static int serverStateId(String block) {
        com.github.retrooper.packetevents.PacketEventsAPI<?> api = com.github.retrooper.packetevents.PacketEvents.getAPI();
        if (api == null) {
            return -1;
        }
        return OreStates.stateId(api.getServerManager().getVersion().toClientVersion(), block);
    }

    @Override
    public String name() {
        return "anti-esp";
    }

    @Override
    public void register(ModuleContext context) {
        playersKey = context.registerComponent("player-hider", PlayerHiderState.class, player -> new PlayerHiderState());
        containersKey = context.registerComponent("container-hider", ContainerHiderState.class,
                player -> new ContainerHiderState());
        PlayerHider players = new PlayerHider(playersKey, visibility.nearbyKey(), simulation.worldMirrorKey(),
                mover, supported);
        ContainerHider containers = new ContainerHider(containersKey, simulation.worldMirrorKey(), stateIds, sender);
        context.addOutboundTracker(players);
        context.addOutboundTracker(containers);
        context.addTickListener(players);
        context.addTickListener(containers);
        playerHider = players;
        containerHider = containers;
    }

    public PlayerHider playerHider() {
        return playerHider;
    }

    public ContainerHider containerHider() {
        return containerHider;
    }

    public ComponentKey<PlayerHiderState> playersKey() {
        return playersKey;
    }

    public ComponentKey<ContainerHiderState> containersKey() {
        return containersKey;
    }
}
