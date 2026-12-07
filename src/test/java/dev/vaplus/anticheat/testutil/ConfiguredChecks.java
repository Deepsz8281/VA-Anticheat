package dev.vaplus.anticheat.testutil;

import dev.vaplus.anticheat.check.CheckDescriptor;

import java.util.List;

/**
 * Checks added in round 8 that have a {@code checks.<id>} section in the bundled config.yml. The
 * config tests add this list to their "every section belongs to a registered check" assertion.
 */
public final class ConfiguredChecks {

    public static final List<CheckDescriptor> ROUND_8 = List.of(
            dev.vaplus.anticheat.check.impl.packet.ClientModsCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.VelocityCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.ScaffoldCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.PhaseCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.CrasherCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.GhostHandCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.CriticalsCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.FastBreakCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.StepCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.JesusCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.VehicleCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.MaceCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.ElytraCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.inventory.InventoryMoveCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.inventory.AutoArmorCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.inventory.AutoTotemCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.FastUseCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.AimCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.PostCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.BlinkCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.SprintCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.HighJumpCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.SilentRotationCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.NukerCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.BlockReachCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.FastLadderCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.InteractCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.BreakingCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.MultiActionsCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.ChatCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.ClientBrandCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.PacketOrderCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.BaritoneCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.FreecamPatternCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.FreecamBaitCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.NoWebCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.EntitySpeedCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.SafeWalkCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.inventory.AutoToolCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.BacktrackCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.PingSpoofCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.AntiAfkCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.AutoFishCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.KeepSprintCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.packet.NoRotateCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.world.TowerCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.AutoPotCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.CrystalAuraCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.combat.InteractReachCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.inventory.InventoryManagerCheck.DESCRIPTOR,
            dev.vaplus.anticheat.check.impl.movement.AntiHungerCheck.DESCRIPTOR);

    private ConfiguredChecks() {
    }
}
