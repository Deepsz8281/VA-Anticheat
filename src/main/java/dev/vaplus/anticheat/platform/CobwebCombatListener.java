package dev.vaplus.anticheat.platform;

import dev.vaplus.anticheat.check.impl.combat.CobwebCoverCheck;
import dev.vaplus.anticheat.player.PlayerData;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.util.BoundingBox;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** A server-side melee rule, not a cheat signal. Runs where the world and entities are owned. */
public final class CobwebCombatListener implements Listener {

    private static final double EDGE_MARGIN = 1.0E-5;
    private static final int MAX_LAYERS = 16;
    private static final int MAX_LAYER_CELLS = 16;

    private final Server server;
    private final BooleanSupplier enabled;
    private final Function<UUID, PlayerData> playerData;

    public CobwebCombatListener(Server server, BooleanSupplier enabled, Function<UUID, PlayerData> playerData) {
        this.server = server;
        this.enabled = enabled;
        this.playerData = playerData;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAttack(PrePlayerAttackEntityEvent event) {
        Player player = event.getPlayer();
        Entity target = event.getAttacked();
        if (event.willAttack() && blocked(player, target)) {
            event.setCancelled(true);
            PlayerData data = playerData.apply(player.getUniqueId());
            if (data != null && data.bukkitPlayer() == player) {
                CobwebCoverCheck.reportBlockedAttack(data, target.getEntityId());
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMeleeDamage(EntityDamageByEntityEvent event) {
        // Block sweep collateral and server/plugin damage fallbacks without flagging them:
        // damage alone doesn't show a direct attempt and could repeat the pre-attack event.
        DamageCause cause = event.getCause();
        if ((cause == DamageCause.ENTITY_ATTACK || cause == DamageCause.ENTITY_SWEEP_ATTACK)
                && event.getDamager() instanceof Player player && blocked(player, event.getEntity())) {
            event.setCancelled(true);
        }
    }

    private boolean blocked(Player player, Entity target) {
        if (!enabled.getAsBoolean() || player == target || !server.isOwnedByCurrentRegion(player)
                || !server.isOwnedByCurrentRegion(target)) {
            return false;
        }
        World world = player.getWorld();
        if (!world.equals(target.getWorld())) {
            return false;
        }
        Location eye = player.getEyeLocation();
        return occluded(eye.getX(), eye.getY(), eye.getZ(), target.getBoundingBox(), (x, y, z) ->
                y >= world.getMinHeight() && y < world.getMaxHeight()
                        && server.isOwnedByCurrentRegion(world, x >> 4, z >> 4)
                        && world.isChunkLoaded(x >> 4, z >> 4)
                        && world.getBlockAt(x, y, z).getType() == Material.COBWEB);
    }

    @FunctionalInterface
    interface CobwebAt {
        boolean test(int x, int y, int z);
    }

    /** Only block if the whole box is covered by intervening webs. A visible edge is legal. */
    static boolean occluded(double x, double y, double z, BoundingBox target, CobwebAt cobwebs) {
        return coveredLayer(x, y, z, target.getMinX(), target.getMaxX(), target.getMinY(), target.getMaxY(),
                target.getMinZ(), target.getMaxZ(), cobwebs, 0)
                || coveredLayer(y, z, x, target.getMinY(), target.getMaxY(), target.getMinZ(), target.getMaxZ(),
                target.getMinX(), target.getMaxX(), cobwebs, 1)
                || coveredLayer(z, x, y, target.getMinZ(), target.getMaxZ(), target.getMinX(), target.getMaxX(),
                target.getMinY(), target.getMaxY(), cobwebs, 2);
    }

    private static boolean coveredLayer(double a, double b, double c, double minA, double maxA,
                                        double minB, double maxB, double minC, double maxC,
                                        CobwebAt cobwebs, int axis) {
        int step = a < minA ? 1 : a > maxA ? -1 : 0;
        if (step == 0) {
            return false;
        }
        double near = step > 0 ? minA : maxA;
        double far = step > 0 ? maxA : minA;
        int layer = (int) Math.floor(a) + step; // a web containing the eye is not intervening cover
        for (int i = 0; i < MAX_LAYERS; i++, layer += step) {
            double plane = step > 0 ? layer + EDGE_MARGIN : layer + 1.0 - EDGE_MARGIN;
            if ((near - plane) * step <= EDGE_MARGIN) {
                break;
            }
            // All possible rays into the box cross this plane. At the near and far box faces
            // the projection scale takes its extreme values. Test both extremes for both edges.
            double tNear = (plane - a) / (near - a);
            double tFar = (plane - a) / (far - a);
            double lowB = projectMin(b, minB, tNear, tFar);
            double highB = projectMax(b, maxB, tNear, tFar);
            double lowC = projectMin(c, minC, tNear, tFar);
            double highC = projectMax(c, maxC, tNear, tFar);
            if (coversProjection(layer, lowB, highB, lowC, highC, cobwebs, axis)) {
                return true;
            }
        }
        return false;
    }

    private static boolean coversProjection(int layer, double lowB, double highB, double lowC, double highC,
                                            CobwebAt cobwebs, int axis) {
        int firstB = (int) Math.floor(lowB - EDGE_MARGIN);
        int lastB = (int) Math.floor(highB + EDGE_MARGIN);
        int firstC = (int) Math.floor(lowC - EDGE_MARGIN);
        int lastC = (int) Math.floor(highC + EDGE_MARGIN);
        long width = (long) lastB - firstB + 1;
        long height = (long) lastC - firstC + 1;
        if (width > MAX_LAYER_CELLS || height > MAX_LAYER_CELLS || width * height > MAX_LAYER_CELLS) {
            return false;
        }
        // Adjacent webs in one layer can cover the hitbox together. A single air/unknown cell
        // prevents us from claiming that this entire layer is cover.
        for (int b = firstB; b <= lastB; b++) {
            for (int c = firstC; c <= lastC; c++) {
                boolean web = switch (axis) {
                    case 0 -> cobwebs.test(layer, b, c);
                    case 1 -> cobwebs.test(c, layer, b);
                    default -> cobwebs.test(b, c, layer);
                };
                if (!web) {
                    return false;
                }
            }
        }
        return true;
    }

    private static double projectMin(double eye, double edge, double near, double far) {
        return eye + Math.min((edge - eye) * near, (edge - eye) * far);
    }

    private static double projectMax(double eye, double edge, double near, double far) {
        return eye + Math.max((edge - eye) * near, (edge - eye) * far);
    }
}
