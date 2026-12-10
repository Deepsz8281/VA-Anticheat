package dev.vaplus.anticheat.check.impl.combat;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAnimation;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.vaplus.anticheat.check.BlockCheck;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.CombatCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.latency.MarkerTracker;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.world.BlockInteraction;
import dev.vaplus.anticheat.world.mirror.BlockPos;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * CrystalAura: repeated reactions to end crystal spawns, or a tight placement and attack loop.
 *
 * <p>The cold reaction signal excludes players who were already swinging. That also excludes
 * ordinary placement swings, which automation such as Argon sends too. The shadow-only loop signal
 * instead pairs a block use with a crystal spawn on that exact base, then requires a quick attack
 * and a quick return to placing on the same base after removal. It measures from acknowledged
 * spawns/removals in client ticks and tolerates the one normal swing after each action. An isolated
 * fast break, unmatched packet, or regular clicking cadence is not enough for the loop signal.
 */
public final class CrystalAuraCheck extends Check implements OutboundPacketCheck, CombatCheck, PacketCheck, BlockCheck {

    public static final int DEFAULT_MAX_REACTION_TICKS = 1;
    public static final int DEFAULT_SAMPLES = 5;
    public static final int DEFAULT_CYCLE_SAMPLES = 6;
    /** A swing this many ticks before the crystal appeared marks the player as already clicking. */
    static final int CLICKING_TICKS = 3;
    private static final int TRACKED = 32;
    private static final int MAX_LINK_TICKS = 12;
    private static final int MAX_LOOP_REACTION_TICKS = 1;
    private static final int MAX_COLD_GAP_TICKS = 40;
    private static final long MAX_LINK_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long NO_TICK = -1L;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("crystalaura", CheckCategory.COMBAT)
            .displayName("CrystalAura")
            .description("Repeated instant crystal attacks and placement/break loops")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE)
            .build();

    private int maxReactionTicks = DEFAULT_MAX_REACTION_TICKS;
    private int samples = DEFAULT_SAMPLES;
    private int cycleSamples = DEFAULT_CYCLE_SAMPLES;
    private boolean checkPlaceBreak;

    private final Crystal[] crystals = new Crystal[TRACKED];
    private int next;
    private int coldRun;
    private Stamp lastColdAttack;
    private long lastSwingTick = NO_TICK;

    private enum LoopPhase { IDLE, WAIT_SPAWN, WAIT_ATTACK, WAIT_REMOVAL, WAIT_REMOVE_ACK, WAIT_REPLACE }

    private LoopPhase phase = LoopPhase.IDLE;
    private BlockPos base;
    private Stamp phaseAt;
    private Crystal loopCrystal;
    private long loopAttackTick = NO_TICK;
    private long expectedSwingTick = NO_TICK;
    private int cycles;
    private boolean loopRaisedBuffer;

    private record Stamp(long tick, long nanos) {
        boolean within(Stamp start, int ticks) {
            return start != null && tick >= start.tick && tick - start.tick <= ticks
                    && nanos - start.nanos <= MAX_LINK_NANOS;
        }
    }

    private static final class Crystal {
        private final int id;
        private final Stamp sent;
        private Stamp seen;

        private Crystal(int id, Stamp sent) {
            this.id = id;
            this.sent = sent;
        }
    }

    public CrystalAuraCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int reaction = options.getInt("max-reaction-ticks", DEFAULT_MAX_REACTION_TICKS);
        maxReactionTicks = reaction >= 0 && reaction <= 5 ? reaction : DEFAULT_MAX_REACTION_TICKS;
        int n = options.getInt("samples", DEFAULT_SAMPLES);
        samples = n >= 2 && n <= 100 ? n : DEFAULT_SAMPLES;
        int cycles = options.getInt("cycle-samples", DEFAULT_CYCLE_SAMPLES);
        cycleSamples = cycles >= 4 && cycles <= 32 ? cycles : DEFAULT_CYCLE_SAMPLES;
        // Timing evidence from crystal PvP is not a proof. Never make this new signal punitive.
        checkPlaceBreak = logOnly() && options.getBoolean("check-place-break", true);
        resetBuffer();
        onReset();
    }

    @Override
    protected void onReset() {
        Arrays.fill(crystals, null);
        next = 0;
        lastSwingTick = NO_TICK;
        clearColdRun();
        clearLoop();
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) {
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            if (packet.getEntityType() == EntityTypes.END_CRYSTAL) {
                Vector3d position = packet.getPosition();
                onCrystalSpawn(packet.getEntityId(), position.getX(), position.getY(), position.getZ(),
                        event.getTasksAfterSend());
            }
        } else if (event.getPacketType() == PacketType.Play.Server.DESTROY_ENTITIES) {
            onEntitiesRemoved(new WrapperPlayServerDestroyEntities(event).getEntityIds(), event.getTasksAfterSend());
        } else if (event.getPacketType() == PacketType.Play.Server.RESPAWN
                || event.getPacketType() == PacketType.Play.Server.JOIN_GAME) {
            resetBuffer();
            onReset();
        }
    }

    /** An actual spawn at the placement coordinates is required; a placement packet is only an attempt. */
    void onCrystalSpawn(int id, double x, double y, double z, List<Runnable> tasksAfterSend) {
        int existing = indexOf(id);
        int slot = existing >= 0 ? existing : next;
        if (existing < 0) {
            next = (next + 1) % TRACKED;
        }
        if (loopCrystal != null && (loopCrystal == crystals[slot] || loopCrystal.id == id)) {
            clearLoop();
        }
        Stamp now = stamp();
        Crystal crystal = new Crystal(id, now);
        crystals[slot] = crystal;
        if (phase == LoopPhase.WAIT_SPAWN && canSampleLoop() && now.within(phaseAt, MAX_LINK_TICKS)
                && x == base.x() + 0.5 && y == base.y() + 1.0 && z == base.z() + 0.5) {
            loopCrystal = crystal;
            phase = LoopPhase.WAIT_ATTACK;
        }
        afterReceipt(tasksAfterSend, () -> {
            if (crystals[slot] == crystal) {
                crystal.seen = stamp();
            }
        });
    }

    void onEntitiesRemoved(int[] ids, List<Runnable> tasksAfterSend) {
        if (ids == null) {
            return;
        }
        for (int id : ids) {
            int index = indexOf(id);
            if (index >= 0) {
                crystals[index] = null;
            }
            Crystal crystal = loopCrystal;
            if (crystal == null || crystal.id != id) {
                continue;
            }
            if (phase != LoopPhase.WAIT_REMOVAL || !canSampleLoop() || !stamp().within(phaseAt, MAX_LINK_TICKS)) {
                clearLoop();
                continue;
            }
            phase = LoopPhase.WAIT_REMOVE_ACK;
            afterReceipt(tasksAfterSend, () -> onRemovalSeen(crystal));
        }
    }

    /** Only a real in-order echo of a marker sent after this packet counts as receipt. */
    private void afterReceipt(List<Runnable> tasksAfterSend, Runnable task) {
        tasksAfterSend.add(() -> {
            MarkerTracker acks = player.acks();
            long before = acks.lastSentMarker();
            long marker = acks.sendMarker();
            if (marker > before && marker == acks.lastSentMarker()) {
                long skipped = acks.skipped();
                acks.whenAcked(marker, () -> {
                    if (acks.isAcked(marker) && acks.skipped() == skipped) {
                        task.run();
                    }
                });
            }
        });
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) {
            return;
        }
        if (event.getPacketType() == PacketType.Play.Client.ANIMATION) {
            InteractionHand hand = phase == LoopPhase.IDLE ? InteractionHand.MAIN_HAND
                    : new WrapperPlayClientAnimation(event).getHand();
            onSwing(hand);
        } else if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            // Native 26.1+ attacks are not sent through the legacy INTERACT_ENTITY combat hook.
            onCrystalAttack(new WrapperPlayClientAttack(event).getEntityId());
        } else if (phase != LoopPhase.IDLE && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY
                && new WrapperPlayClientInteractEntity(event).getAction() != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
            clearLoop();
        }
    }

    void onSwing(InteractionHand hand) {
        lastSwingTick = player.clientTicks();
        if (phase != LoopPhase.IDLE) {
            if (hand == InteractionHand.MAIN_HAND && expectedSwingTick == lastSwingTick) {
                expectedSwingTick = NO_TICK;
            } else {
                clearLoop();
            }
        }
    }

    @Override
    public void onBlockInteraction(BlockInteraction interaction) {
        if (!canSampleLoop() || interaction.kind() != BlockInteraction.Kind.PLACE
                || interaction.hand() != InteractionHand.MAIN_HAND) {
            clearLoop();
            return;
        }
        Stamp now = stamp();
        int x = interaction.blockX(), y = interaction.blockY(), z = interaction.blockZ();
        boolean continues = phase == LoopPhase.WAIT_REPLACE && now.tick > loopAttackTick
                && now.within(phaseAt, MAX_LOOP_REACTION_TICKS)
                && x == base.x() && y == base.y() && z == base.z();
        if (!continues) {
            clearLoop();
            base = new BlockPos(x, y, z);
        }
        loopCrystal = null;
        phase = LoopPhase.WAIT_SPAWN;
        phaseAt = now;
        expectedSwingTick = now.tick;
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (attack.attacked()) {
            onCrystalAttack(attack.entityId());
        }
    }

    void onCrystalAttack(int entityId) {
        int slot = indexOf(entityId);
        if (slot < 0) {
            clearLoop();
            clearColdRun();
            return;
        }
        Crystal crystal = crystals[slot];
        crystals[slot] = null; // duplicate attacks cannot count as a second reaction
        Stamp now = stamp();
        if (isExempt() || !now.within(crystal.sent, MAX_LINK_TICKS) || crystal.seen == null) {
            clearLoop();
            clearColdRun();
            return;
        }
        if (phase == LoopPhase.WAIT_ATTACK && loopCrystal == crystal) {
            clearColdRun(); // one crystal contributes to at most one signal
            if (canSampleLoop() && now.tick > phaseAt.tick && now.within(phaseAt, MAX_LINK_TICKS)
                    && now.within(crystal.seen, MAX_LOOP_REACTION_TICKS)) {
                phase = LoopPhase.WAIT_REMOVAL;
                phaseAt = now;
                loopAttackTick = now.tick;
                expectedSwingTick = now.tick;
            } else {
                clearLoop();
                lowerBuffer();
            }
            return;
        }
        clearLoop();
        if ((lastSwingTick != NO_TICK && lastSwingTick >= crystal.seen.tick - CLICKING_TICKS)
                || !now.within(crystal.seen, maxReactionTicks)) {
            clearColdRun();
            lowerBuffer();
            return;
        }
        if (!now.within(lastColdAttack, MAX_COLD_GAP_TICKS)) {
            clearColdRun();
        }
        lastColdAttack = now;
        if (++coldRun >= samples) {
            clearColdRun();
            report("spawn-reaction", samples, maxReactionTicks);
        }
    }

    private void onRemovalSeen(Crystal crystal) {
        if (phase != LoopPhase.WAIT_REMOVE_ACK || loopCrystal != crystal) {
            return;
        }
        Stamp now = stamp();
        if (!canSampleLoop() || !now.within(phaseAt, MAX_LINK_TICKS)) {
            clearLoop();
            return;
        }
        phase = LoopPhase.WAIT_REPLACE;
        phaseAt = now;
        if (++cycles >= cycleSamples) {
            cycles = 0;
            if (!loopRaisedBuffer) {
                // Do not combine cold and loop evidence. Keep the loop's buffer only in this chain.
                resetBuffer();
                loopRaisedBuffer = true;
            }
            report("place-break-loop", cycleSamples, MAX_LOOP_REACTION_TICKS);
        }
    }

    private boolean canSampleLoop() {
        return checkPlaceBreak && enabled() && player.tickEndMode() && !player.bypassing() && !isExempt()
                && player.abilities().gameMode() != GameMode.CREATIVE && !player.vehicle().inVehicle();
    }

    private void report(String signal, int samples, int maxTicks) {
        boolean flag = raiseBuffer(1.0);
        boolean watching = debugging();
        if (flag || watching) {
            String details = "signal=" + signal + " samples=" + samples + " max-reaction-ticks=" + maxTicks;
            if (watching) {
                debug(details + " buffer=" + buffer());
            }
            if (flag) {
                violation(details);
            }
        }
    }

    private Stamp stamp() {
        return new Stamp(player.clientTicks(), player.context().time().nanoTime());
    }

    private int indexOf(int id) {
        for (int i = 0; i < TRACKED; i++) {
            Crystal crystal = crystals[i];
            if (crystal != null && crystal.id == id) {
                return i;
            }
        }
        return -1;
    }

    private void clearColdRun() {
        coldRun = 0;
        lastColdAttack = null;
    }

    private void clearLoop() {
        if (phase == LoopPhase.IDLE) {
            return;
        }
        if (loopRaisedBuffer) {
            resetBuffer();
            loopRaisedBuffer = false;
        }
        phase = LoopPhase.IDLE;
        base = null;
        phaseAt = null;
        loopCrystal = null;
        loopAttackTick = NO_TICK;
        expectedSwingTick = NO_TICK;
        cycles = 0;
    }
}
