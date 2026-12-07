package dev.vaplus.anticheat.check.impl.inventory;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import dev.vaplus.anticheat.check.BlockCheck;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.CombatCheck;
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
 *   <li>{@code swap-back}: a hotbar switch after an attack or a dig start in the same client tick.
 *       Vanilla handles the hotbar keys before attack and dig in {@code Minecraft.handleKeybinds},
 *       mouse-wheel switches are sent at the start of the next tick, and pick-block is either
 *       server-side (1.21.4+) or sent in the next tick, so no vanilla switch follows the action in
 *       the same tick. Silent-swap AutoWeapon/AutoTool switch, act and switch back at once.</li>
 *   <li>{@code same-tick}: the hotbar switch lands in exactly the same tick as the following attack
 *       or dig start for {@code same-tick-samples} switch-then-act sequences in a row. A human pressing
 *       a number key and clicking hits the same 50 ms tick only sometimes; switches the client makes
 *       on the attack or break event always do. Experimental.</li>
 * </ul>
 * Only sequences where the action follows within {@code max-gap-ticks} of the switch are samples.
 */
public final class AutoToolCheck extends Check implements PacketCheck, CombatCheck, BlockCheck {

    public static final int DEFAULT_SAME_TICK_SAMPLES = 8;
    public static final int DEFAULT_MAX_GAP_TICKS = 10;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("autotool", CheckCategory.INVENTORY)
            .displayName("AutoTool")
            .description("Hotbar switches timed by attacks or block breaking (AutoTool, AutoWeapon)")
            .defaults(CheckDefaults.of(CheckCategory.INVENTORY)
                    .withBufferLimit(2.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(6.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.GAMEMODE_CHANGE)
            .build();

    private boolean checkSwapBack = true;
    private boolean checkSameTick = true;
    private int sameTickSamples = DEFAULT_SAME_TICK_SAMPLES;
    private int maxGapTicks = DEFAULT_MAX_GAP_TICKS;

    private long actionTick = Long.MIN_VALUE;
    private String actionName;
    private long switchTick = Long.MIN_VALUE / 2;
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
    }

    @Override
    protected void onReset() {
        switchPending = false;
        sameTickRun = 0;
        actionTick = Long.MIN_VALUE;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            onSlot(new WrapperPlayClientHeldItemChange(event).getSlot());
        }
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
        if (!player.tickEndMode() || slot < 0 || slot > 8) {
            return;
        }
        long now = player.clientTicks();
        if (checkSwapBack && actionTick == now && !isExempt()) {
            flag("swap-back hotbar switch to slot " + slot + " after the " + actionName + " in the same tick");
        }
        switchTick = now;
        switchPending = true;
    }

    /** Primitive entry point (tests): an attack or dig start in the current client tick. */
    void onAction(String name) {
        if (!player.tickEndMode()) {
            return;
        }
        long now = player.clientTicks();
        actionTick = now;
        actionName = name;
        if (!switchPending) {
            return;
        }
        switchPending = false;
        long gap = now - switchTick;
        if (!checkSameTick || gap > maxGapTicks || isExempt()) {
            return;
        }
        if (gap > 0) {
            sameTickRun = 0;
            lowerBuffer();
            return;
        }
        if (++sameTickRun >= sameTickSamples) {
            sameTickRun = 0;
            flag("same-tick " + sameTickSamples + " hotbar switches in a row landed in the tick of the "
                    + name);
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
