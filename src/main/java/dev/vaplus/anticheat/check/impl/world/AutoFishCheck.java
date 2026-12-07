package dev.vaplus.anticheat.check.impl.world;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerJoinGame;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.List;

/**
 * AutoFish: reeling in a bite with machine-like reaction times.
 *
 * <p>The server spawns the player's bobber ({@code SPAWN_ENTITY} fishing bobber whose data field is
 * the owner's entity id) and sets its "biting" entity data (index {@link #BITING_INDEX}, vanilla
 * {@code FishingHook.DATA_BITING}) when a fish bites. The reaction is counted in client ticks from
 * the moment the client provably processed that packet (second bracket marker) to the reel-in
 * ({@code USE_ITEM}) while the bobber still exists.
 * <ul>
 *   <li>{@code fast}: {@code fast-samples} catches in a row with a reaction of at most
 *       {@code fast-ticks} ticks (human reactions to the bobber dip take about 4 ticks or more).</li>
 *   <li>{@code constant}: {@code constant-samples} catches in a row whose reactions differ by at most
 *       {@code constant-spread} ticks (fixed-delay bots).</li>
 * </ul>
 * Experimental; a plain timing pattern.
 */
public final class AutoFishCheck extends Check implements PacketCheck, OutboundPacketCheck {

    /** {@code FishingHook}: index 8 = hooked entity, index 9 = biting (after the 8 entity fields). */
    public static final int BITING_INDEX = 9;
    public static final int DEFAULT_FAST_TICKS = 1;
    public static final int DEFAULT_FAST_SAMPLES = 5;
    public static final int DEFAULT_CONSTANT_SAMPLES = 10;
    public static final int DEFAULT_CONSTANT_SPREAD = 1;
    /** Reactions slower than this are no catch attempt of a bot (and end any run). */
    static final int MAX_REACTION_TICKS = 60;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("autofish", CheckCategory.WORLD)
            .displayName("AutoFish")
            .description("Reeling in bites with inhumanly fast or constant reaction times")
            .defaults(CheckDefaults.of(CheckCategory.WORLD)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE)
            .build();

    private int fastTicks = DEFAULT_FAST_TICKS;
    private int fastSamples = DEFAULT_FAST_SAMPLES;
    private int constantSamples = DEFAULT_CONSTANT_SAMPLES;
    private int constantSpread = DEFAULT_CONSTANT_SPREAD;

    private int selfId = Integer.MIN_VALUE;
    private int bobberId = Integer.MIN_VALUE;
    private int biteEpoch;
    private long biteTick = Long.MIN_VALUE;
    private int fastRun;
    private int constantRun;
    private long constantMin;
    private long constantMax;

    public AutoFishCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int fast = options.getInt("fast-ticks", DEFAULT_FAST_TICKS);
        fastTicks = fast >= 0 && fast <= 10 ? fast : DEFAULT_FAST_TICKS;
        int samples = options.getInt("fast-samples", DEFAULT_FAST_SAMPLES);
        fastSamples = samples >= 2 && samples <= 100 ? samples : DEFAULT_FAST_SAMPLES;
        int constant = options.getInt("constant-samples", DEFAULT_CONSTANT_SAMPLES);
        constantSamples = constant >= 3 && constant <= 100 ? constant : DEFAULT_CONSTANT_SAMPLES;
        int spread = options.getInt("constant-spread", DEFAULT_CONSTANT_SPREAD);
        constantSpread = spread >= 0 && spread <= 10 ? spread : DEFAULT_CONSTANT_SPREAD;
    }

    @Override
    protected void onReset() {
        fastRun = 0;
        constantRun = 0;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.JOIN_GAME) {
            selfId = new WrapperPlayServerJoinGame(event).getEntityId();
            bobberId = Integer.MIN_VALUE;
        } else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            if (packet.getEntityType() == EntityTypes.FISHING_BOBBER) {
                onBobberSpawn(packet.getEntityId(), packet.getData());
            }
        } else if (type == PacketType.Play.Server.ENTITY_METADATA && bobberId != Integer.MIN_VALUE) {
            WrapperPlayServerEntityMetadata packet = new WrapperPlayServerEntityMetadata(event);
            if (packet.getEntityId() != bobberId) {
                return;
            }
            for (EntityData<?> data : packet.getEntityMetadata()) {
                if (data.getIndex() == BITING_INDEX && data.getValue() instanceof Boolean biting) {
                    onBiting(biting, event.getTasksAfterSend());
                }
            }
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES && bobberId != Integer.MIN_VALUE) {
            int[] ids = new WrapperPlayServerDestroyEntities(event).getEntityIds();
            if (ids != null) {
                for (int id : ids) {
                    if (id == bobberId) {
                        onBobberGone();
                    }
                }
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            onReelIn();
        }
    }

    /** Primitive entry point (tests): the player's own entity id from the join packet. */
    void onJoin(int entityId) {
        selfId = entityId;
        bobberId = Integer.MIN_VALUE;
    }

    /** Primitive entry point (tests): a bobber spawned; {@code owner} is the spawn data field. */
    void onBobberSpawn(int entityId, int owner) {
        if (owner == selfId && selfId != Integer.MIN_VALUE) {
            bobberId = entityId;
            biteTick = Long.MIN_VALUE;
            biteEpoch++;
        }
    }

    /** Primitive entry point (tests): the own bobber's "biting" flag changed. */
    void onBiting(boolean biting, List<Runnable> tasksAfterSend) {
        int epoch = ++biteEpoch;
        if (!biting) {
            biteTick = Long.MIN_VALUE;
            return;
        }
        player.acks().bracket(tasksAfterSend, null, () -> {
            if (epoch == biteEpoch) {
                biteTick = player.clientTicks();
            }
        });
    }

    /** Primitive entry point (tests): the own bobber was removed. */
    void onBobberGone() {
        bobberId = Integer.MIN_VALUE;
        biteTick = Long.MIN_VALUE;
        biteEpoch++;
    }

    /** Primitive entry point (tests): the player used the held item (reels in while a bobber is out). */
    void onReelIn() {
        if (bobberId == Integer.MIN_VALUE || biteTick == Long.MIN_VALUE) {
            return;
        }
        long reaction = Math.max(0L, player.clientTicks() - biteTick);
        biteTick = Long.MIN_VALUE;
        if (isExempt()) {
            return;
        }
        if (reaction > MAX_REACTION_TICKS) {
            fastRun = 0;
            constantRun = 0;
            return;
        }
        fast(reaction);
        constant(reaction);
    }

    private void fast(long reaction) {
        if (reaction > fastTicks) {
            fastRun = 0;
            return;
        }
        if (++fastRun >= fastSamples) {
            fastRun = 0;
            flag("fast " + fastSamples + " catches in a row reeled in within " + fastTicks + " ticks of the bite");
        }
    }

    private void constant(long reaction) {
        if (constantRun == 0) {
            constantMin = reaction;
            constantMax = reaction;
            constantRun = 1;
            return;
        }
        long min = Math.min(constantMin, reaction);
        long max = Math.max(constantMax, reaction);
        if (max - min > constantSpread) {
            constantRun = 1;
            constantMin = reaction;
            constantMax = reaction;
            lowerBuffer();
            return;
        }
        constantMin = min;
        constantMax = max;
        if (++constantRun >= constantSamples) {
            constantRun = 0;
            flag("constant " + constantSamples + " catches in a row with reactions of " + min + "-" + max + " ticks");
        }
    }

    private void flag(String details) {
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }
}
