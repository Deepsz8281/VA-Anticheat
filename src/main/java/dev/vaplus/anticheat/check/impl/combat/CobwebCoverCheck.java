package dev.vaplus.anticheat.check.impl.combat;

import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.player.PlayerData;

/** Reports a blocked melee attempt under the server's cobweb rule, not evidence of cheating. */
public final class CobwebCoverCheck extends Check {

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("cobweb-cover", CheckCategory.COMBAT)
            .displayName("CobwebCover")
            .description("Direct melee attempts blocked by full cobweb cover")
            .defaults(CheckDefaults.of(CheckCategory.COMBAT).withProfile("alerts-only"))
            .withoutCombatMitigation()
            .build();

    public CobwebCoverCheck(PlayerData player) {
        super(player, DESCRIPTOR);
    }

    /** Called after the region-thread listener blocks an attack. Only the target ID is needed on the packet thread. */
    public static void reportBlockedAttack(PlayerData player, int targetId) {
        if (player.disconnecting() || player.bypassing()) {
            return;
        }
        player.transport().runOnOwnerThread(() -> {
            if (player.disconnecting() || player.bypassing()
                    || !player.context().settings().blockAttacksThroughCobwebs()) {
                return;
            }
            player.checks().syncSettings();
            CobwebCoverCheck check = player.checks().get(CobwebCoverCheck.class);
            if (check == null || !check.enabled() || check.isExempt()) {
                return;
            }
            try {
                String details = "rule=cobweb-cover target=" + targetId;
                if (check.debugging()) {
                    check.debug(details);
                }
                check.violation(details);
            } catch (RuntimeException | LinkageError error) {
                player.context().errors().report(check, error);
            }
        });
    }
}
