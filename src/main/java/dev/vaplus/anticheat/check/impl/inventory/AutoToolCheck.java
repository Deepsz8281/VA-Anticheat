package dev.vaplus.anticheat.check.impl.inventory;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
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
import dev.vaplus.anticheat.check.impl.combat.EntityAttack;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.world.BlockInteraction;

/**
 * AutoTool / AutoWeapon (1.21.2+ clients, which mark the end of every client tick): hotbar switches
 * that are timed by the attack or the block break instead of by the player.
 *
 * <ul>
 *   <li>{@code swap-back}: start from a known slot, switch, act and return to that exact slot in
 *       the same client tick. Merely observing a slot packet after an action is not enough.</li>
 *   <li>{@code same-tick}: the hotbar switch lands in exactly the same tick as the following attack
 *       or dig start for {@code same-tick-samples} switch-then-act sequences in a row. Humans can
 *       legitimately do this, so it is available in debug only and never adds evidence.</li>
 * </ul>
 * Only sequences where the action follows within {@code max-gap-ticks} of the switch are samples.
 */
public final class AutoToolCheck extends Check implements PacketCheck, OutboundPacketCheck, CombatCheck, BlockCheck {

    public static final int DEFAULT_SAME_TICK_SAMPLES = 8;
    public static final int DEFAULT_MAX_GAP_TICKS = 10;
    private static final int SWAP_BACK_WINDOW_TICKS = 100;
    private static final int UNKNOWN_SLOT = -1;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("autotool", CheckCategory.INVENTORY)
            .displayName("AutoTool")
            .description("Hotbar switches timed by attacks or block breaking (AutoTool, AutoWeapon)")
            .defaults(CheckDefaults.of(CheckCategory.INVENTORY)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(6.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.TELEPORT, ExemptionCause.VEHICLE)
            .build();

    private boolean checkSwapBack = true;
    private boolean checkSameTick = true;
    private int sameTickSamples = DEFAULT_SAME_TICK_SAMPLES;
    private int maxGapTicks = DEFAULT_MAX_GAP_TICKS;

    private long actionTick = Long.MIN_VALUE;
    private String actionName;
    private long switchTick = Long.MIN_VALUE / 2;
    private long lastSwapBackTick = Long.MIN_VALUE / 2;
    private long serverSlotAtNanos = Long.MIN_VALUE / 2;
    private int selectedSlot = UNKNOWN_SLOT;
    private int priorSlot = UNKNOWN_SLOT;
    private int returnSlot = UNKNOWN_SLOT;
    private boolean switchPending;
    private int sameTickRun;

    public AutoToolCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        checkSwapBack = options.getBoolean("check-swap-back", true);
        checkSameTick = options.getBoolean("check-same-tick", true);
        int samples = options.getInt("same-tick-samples", DEFAULT_SAME_TICK_SAMPLES);
        sameTickSamples = samples >= 3 && samples <= 100 ? samples : DEFAULT_SAME_TICK_SAMPLES;
        int gap = options.getInt("max-gap-ticks", DEFAULT_MAX_GAP_TICKS);
        maxGapTicks = gap >= 1 && gap <= 100 ? gap : DEFAULT_MAX_GAP_TICKS;
        resetBuffer();
        onReset();
    }

    @Override
    protected void onReset() {
        switchPending = false;
        sameTickRun = 0;
        actionTick = Long.MIN_VALUE;
        switchTick = Long.MIN_VALUE / 2;
        lastSwapBackTick = Long.MIN_VALUE / 2;
        selectedSlot = UNKNOWN_SLOT;
        priorSlot = UNKNOWN_SLOT;
        returnSlot = UNKNOWN_SLOT;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            onSlot(new WrapperPlayClientHeldItemChange(event).getSlot());
        } else if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            // Native 26.1+ attacks do not go through the legacy combat hook.
            onAction("attack");
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) {
            return;
        }
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.HELD_ITEM_CHANGE) {
            onServerSlotChange();
        } else if (type == PacketType.Play.Server.RESPAWN || type == PacketType.Play.Server.JOIN_GAME) {
            onSlotReset();
        }
    }

    void onServerSlotChange() {
        serverSlotAtNanos = player.context().time().nanoTime();
        onSlotReset();
    }

    private void onSlotReset() {
        // A server override changes the selected slot without a matching client selection packet.
        resetBuffer();
        onReset();
    }

    @Override
    public void onAttack(EntityAttack attack) {
        if (attack.attacked()) {
            onAction("attack");
        }
    }

    @Override
    public void onBlockInteraction(BlockInteraction interaction) {
        if (interaction.kind() == BlockInteraction.Kind.DIG_START) {
            onAction("dig");
        }
    }

    /** Primitive entry point (tests): a hotbar switch to {@code slot} in the current client tick. */
    void onSlot(int slot) {
        if (slot < 0 || slot > 8 || !slotJudgeable()) {
            onSlotReset();
            return;
        }
        int previous = selectedSlot;
        selectedSlot = slot;
        if (!exactTick()) {
            return;
        }
        long now = player.clientTicks();
        if (actionTick == now) {
            if (checkSwapBack && returnSlot == slot) {
                if (now - lastSwapBackTick > SWAP_BACK_WINDOW_TICKS) {
                    resetBuffer();
                }
                lastSwapBackTick = now;
                flag("swap-back slots=" + slot + "->" + previous + "->" + slot + " action=" + actionName);
            }
            switchPending = false;
            returnSlot = UNKNOWN_SLOT;
            return;
        }
        priorSlot = switchTick != now && previous != slot ? previous : UNKNOWN_SLOT;
        switchTick = now;
        switchPending = previous != slot;
    }

    /** Primitive entry point (tests): an attack or dig start in the current client tick. */
    void onAction(String name) {
        if (!exactTick()) {
            return;
        }
        if (!slotJudgeable()) {
            onSlotReset();
            return;
        }
        long now = player.clientTicks();
        boolean firstAction = actionTick != now;
        returnSlot = firstAction && switchPending && switchTick == now ? priorSlot : UNKNOWN_SLOT;
        actionTick = now;
        actionName = name;
        if (!switchPending) {
            return;
        }
        switchPending = false;
        long gap = now - switchTick;
        if (!checkSameTick || !debugging() || gap > maxGapTicks) {
            sameTickRun = 0;
            return;
        }
        if (gap > 0) {
            sameTickRun = 0;
            return;
        }
        if (++sameTickRun >= sameTickSamples) {
            sameTickRun = 0;
            debug("same-tick (diagnostic only) samples=" + sameTickSamples + " action=" + name);
        }
    }

    private boolean exactTick() {
        return player.tickEndMode() && player.clientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_2);
    }

    private boolean slotJudgeable() {
        long sinceOverride = (player.context().time().nanoTime() - serverSlotAtNanos) / 1_000_000L;
        return !isExempt() && !player.vehicle().inVehicle()
                && sinceOverride > 250L + 2L * Math.max(0L, player.acks().smoothedRttMillis());
    }

    private void flag(String details) {
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
            resetBuffer();
        }
    }
}
