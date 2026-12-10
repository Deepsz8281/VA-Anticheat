package dev.vaplus.anticheat.check.impl.packet;

import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import dev.vaplus.anticheat.check.impl.inventory.AutoToolCheck;
import dev.vaplus.anticheat.check.impl.world.AutoFishCheck;

import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.module.AnticheatModule;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.module.ModuleContext;
import dev.vaplus.anticheat.simulation.SimulationModule;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

/**
 * Protocol-level checks. The world mirror is optional and only supplies context for targeted signals.
 */
public final class PacketChecksModule implements AnticheatModule {

    private final SimulationModule simulation;

    public PacketChecksModule() {
        this(null);
    }

    public PacketChecksModule(SimulationModule simulation) {
        this.simulation = simulation;
    }

    @Override
    public String name() {
        return "packet-checks";
    }

    @Override
    public void register(ModuleContext context) {
        ComponentKey<WorldMirror> world = simulation != null ? simulation.worldMirrorKey() : null;
        context.registerCheck(BadPacketsCheck.DESCRIPTOR, player -> new BadPacketsCheck(player, world));
        context.registerCheck(TimerCheck.DESCRIPTOR, TimerCheck::new);
        context.registerCheck(CrasherCheck.DESCRIPTOR, CrasherCheck::new);
        context.registerCheck(PostCheck.DESCRIPTOR, PostCheck::new);
        context.registerCheck(BlinkCheck.DESCRIPTOR, BlinkCheck::new);
        context.registerCheck(MultiActionsCheck.DESCRIPTOR, MultiActionsCheck::new);
        context.registerCheck(ChatCheck.DESCRIPTOR, ChatCheck::new);
        context.registerCheck(ClientBrandCheck.DESCRIPTOR, ClientBrandCheck::new);
        context.registerCheck(ClientModsCheck.DESCRIPTOR, ClientModsCheck::new);
        context.registerCheck(PacketOrderCheck.DESCRIPTOR, PacketOrderCheck::new);
        context.registerCheck(PingSpoofCheck.DESCRIPTOR, PingSpoofCheck::new);
        context.registerCheck(BacktrackCheck.DESCRIPTOR, BacktrackCheck::new);
        context.registerCheck(AntiAfkCheck.DESCRIPTOR, AntiAfkCheck::new);
        context.registerCheck(AutoToolCheck.DESCRIPTOR, AutoToolCheck::new);
        context.registerCheck(AutoFishCheck.DESCRIPTOR, AutoFishCheck::new);
        context.registerCheck(NoRotateCheck.DESCRIPTOR, NoRotateCheck::new);
        context.addOutboundTracker((player, event) -> {
            var type = event.getPacketType();
            if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.CHUNK_BATCH_END
                    || type == PacketType.Play.Server.RESPAWN) {
                player.checks().get(PacketOrderCheck.class).onTrackedSend(event);
            }
        });
    }

    /** Descriptors in registration order (tests, diagnostics). */
    public static CheckDescriptor[] descriptors() {
        return new CheckDescriptor[]{BadPacketsCheck.DESCRIPTOR, TimerCheck.DESCRIPTOR, CrasherCheck.DESCRIPTOR,
                PostCheck.DESCRIPTOR, BlinkCheck.DESCRIPTOR, MultiActionsCheck.DESCRIPTOR, ChatCheck.DESCRIPTOR,
                ClientBrandCheck.DESCRIPTOR, ClientModsCheck.DESCRIPTOR, PacketOrderCheck.DESCRIPTOR, PingSpoofCheck.DESCRIPTOR,
                BacktrackCheck.DESCRIPTOR, AntiAfkCheck.DESCRIPTOR, AutoToolCheck.DESCRIPTOR, AutoFishCheck.DESCRIPTOR,
                NoRotateCheck.DESCRIPTOR};
    }
}
