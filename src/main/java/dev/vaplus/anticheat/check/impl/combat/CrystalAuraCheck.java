package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;

import java.util.List;

/**
 * CrystalAura: end crystals broken the instant they appear on the client, over and over.
 *
 * <p>For every end crystal the server spawns, the client tick in which the client provably processed
 * the spawn (second bracket marker) is remembered. An attack on that crystal gives a reaction time in
 * client ticks. Auras break on the spawn tick or the next; a human has to see the crystal, aim and
 * click, which takes several ticks. {@code samples} crystal breaks in a row with a reaction of at
 * most {@code max-reaction-ticks} are flagged. Breaks of crystals that existed before the player
 * saw them (no spawn acknowledged yet) are no samples. Neither are breaks by a player who was already
 * swinging in the {@link #CLICKING_TICKS} ticks before the crystal appeared: a fast clicker aiming at
 * the spot hits a new crystal at once by chance, an aura does not click at nothing first.
 * Experimental.
 */
public final class CrystalAuraCheck extends Check implements OutboundPacketCheck, CombatCheck, PacketCheck {

    public static final int DEFAULT_MAX_REACTION_TICKS = 1;
    public static final int DEFAULT_SAMPLES = 5;
    /** Longer reactions end a run. */
    static final int HUMAN_TICKS = 3;
    /** A swing this many ticks before the crystal appeared marks the player as already clicking. */
    static final int CLICKING_TICKS = 3;
    private static final int TRACKED = 32;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("crystalaura", CheckCategory.COMBAT)
            .displayName("CrystalAura")
            .description("End crystals broken the instant they appear, repeatedly")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE)
            .build();

    private int maxReactionTicks = DEFAULT_MAX_REACTION_TICKS;
    private int samples = DEFAULT_SAMPLES;

    private final int[] ids = new int[TRACKED];
    private final long[] seenTicks = new long[TRACKED];
    private int next;
    private int run;
    private long lastSwingTick = Long.MIN_VALUE / 2;

    public CrystalAuraCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        java.util.Arrays.fill(ids, Integer.MIN_VALUE);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int reaction = options.getInt("max-reaction-ticks", DEFAULT_MAX_REACTION_TICKS);
        maxReactionTicks = reaction >= 0 && reaction <= 5 ? reaction : DEFAULT_MAX_REACTION_TICKS;
        int n = options.getInt("samples", DEFAULT_SAMPLES);
        samples = n >= 2 && n <= 100 ? n : DEFAULT_SAMPLES;
    }

    @Override
    protected void onReset() {
        run = 0;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            if (packet.getEntityType() == EntityTypes.END_CRYSTAL) {
                onCrystalSpawn(packet.getEntityId(), event.getTasksAfterSend());
            }
        }
    }

    /** Primitive entry point (tests): the server spawned an end crystal. */
    void onCrystalSpawn(int entityId, List<Runnable> tasksAfterSend) {
        int slot = next;
        next = (next + 1) % TRACKED;
        ids[slot] = entityId;
        seenTicks[slot] = Long.MIN_VALUE;
        player.acks().bracket(tasksAfterSend, null, () -> {
            if (ids[slot] == entityId) {
                seenTicks[slot] = player.clientTicks();
            }
        });
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.ANIMATION) {
            onSwing();
        }
    }

    /** Primitive entry point (tests): an arm swing (vanilla swings after every attack, too). */
    void onSwing() {
        lastSwingTick = player.clientTicks();
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (attack.attacked()) {
            onCrystalAttack(attack.entityId());
        }
    }

    /** Primitive entry point (tests): an attack on an entity. */
    void onCrystalAttack(int entityId) {
        for (int i = 0; i < TRACKED; i++) {
            if (ids[i] != entityId) {
                continue;
            }
            long seen = seenTicks[i];
            ids[i] = Integer.MIN_VALUE;
            if (seen == Long.MIN_VALUE || isExempt() || lastSwingTick >= seen - CLICKING_TICKS) {
                return;
            }
            long reaction = Math.max(0L, player.clientTicks() - seen);
            if (reaction > maxReactionTicks) {
                if (reaction >= HUMAN_TICKS) {
                    run = 0;
                    lowerBuffer();
                }
                return;
            }
            if (++run >= samples) {
                run = 0;
                String details = samples + " crystals in a row broken within " + maxReactionTicks
                        + " ticks of appearing";
                if (debugging()) {
                    debug(details + " buffer=" + buffer());
                }
                if (raiseBuffer(1.0)) {
                    violation(details);
                }
            }
            return;
        }
    }
}
