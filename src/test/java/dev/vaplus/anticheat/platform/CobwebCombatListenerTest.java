package dev.vaplus.anticheat.platform;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import dev.vaplus.anticheat.check.impl.combat.CobwebCoverCheck;
import dev.vaplus.anticheat.config.ConfigSnapshot;
import dev.vaplus.anticheat.config.SettingsParser;
import dev.vaplus.anticheat.player.PacketTransport;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.testutil.Configs;
import dev.vaplus.anticheat.testutil.TestContexts;
import dev.vaplus.anticheat.violation.ViolationRecord;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static dev.vaplus.anticheat.platform.CobwebCombatListener.occluded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CobwebCombatListenerTest {

    private static final int TARGET_ID = 42;
    private static final BoundingBox PLAYER = new BoundingBox(2.7, 64.0, 0.2, 3.3, 65.8, 0.8);
    private static final BoundingBox VISIBLE_EDGE = new BoundingBox(2.7, 64.0, 0.65, 3.3, 65.8, 1.25);

    @Test
    void blockedDirectAttackFlagsNormallyOnceEvenIfDamageAlsoArrives() throws Exception {
        Fixture fixture = new Fixture();
        assertTrue(fixture.attack());
        assertTrue(fixture.damage(DamageCause.ENTITY_ATTACK));
        assertEquals(1, fixture.reports.size());
        assertTrue(fixture.harness.flags.events().isEmpty(), "do not flag on the region thread");

        assertTrue(fixture.attack(), "a distinct attack must still flag, even in the same tick");
        fixture.runReports();

        CobwebCoverCheck check = fixture.data.checks().get(CobwebCoverCheck.class);
        assertEquals(2, check.violationCount());
        assertEquals(2.0, check.violationLevel());
        assertEquals(2, fixture.harness.flags.events().size());
        assertEquals(2, fixture.harness.alerts.alerts().size());
        List<ViolationRecord> records = fixture.harness.violationLog.query(fixture.uuid, 0, 10).join();
        assertEquals(List.of("rule=cobweb-cover target=42", "rule=cobweb-cover target=42"),
                records.stream().map(ViolationRecord::details).toList());
        var metrics = fixture.harness.processor.metrics().detail(check.slot(), "cobweb-cover");
        assertEquals(2, metrics.flags());
        assertEquals(0, metrics.shadowFlags());
        assertFalse(fixture.data.combatMitigated(fixture.harness.time.nanoTime()));
        assertTrue(fixture.harness.punishments.executions().isEmpty());
    }

    @Test
    void sweepAndDamageOnlyPathsBlockWithoutFlagging() {
        Fixture fixture = new Fixture();
        assertTrue(fixture.damage(DamageCause.ENTITY_SWEEP_ATTACK));
        assertTrue(fixture.damage(DamageCause.ENTITY_ATTACK));
        assertFalse(fixture.damage(DamageCause.PROJECTILE));
        assertTrue(fixture.reports.isEmpty());
    }

    @Test
    void visibleEdgeNeitherCancelsNorFlags() {
        Fixture fixture = new Fixture();
        fixture.eyeZ = 0.96;
        fixture.box = VISIBLE_EDGE;
        assertFalse(fixture.attack());
        assertFalse(fixture.damage(DamageCause.ENTITY_ATTACK));
        assertTrue(fixture.reports.isEmpty());
    }

    @Test
    void unloadedAndUnownedChunksNeitherCancelNorFlag() {
        Fixture fixture = new Fixture();
        fixture.chunkLoaded = false;
        assertFalse(fixture.attack());
        fixture.chunkLoaded = true;
        fixture.chunkOwned = false;
        assertFalse(fixture.attack());
        assertTrue(fixture.reports.isEmpty());
    }

    @Test
    void turningOffRuleAllowsCoveredAttacksAndSweepDamage() {
        Fixture fixture = new Fixture();
        fixture.harness.context.updateSettings(SettingsParser.parse(Configs.fromString("""
                combat-rules:
                  block-attacks-through-cobwebs: false
                """)).global());
        assertFalse(fixture.attack());
        assertFalse(fixture.damage(DamageCause.ENTITY_SWEEP_ATTACK));
        assertTrue(fixture.reports.isEmpty());
    }

    @Test
    void checkMuteOnReloadSuppressesQueuedFlagsButKeepsTheRule() throws Exception {
        Fixture fixture = new Fixture();
        assertTrue(fixture.attack());
        ConfigSnapshot config = SettingsParser.parse(Configs.fromString("""
                checks:
                  cobweb-cover:
                    enabled: false
                """));
        fixture.harness.registry.applySettings(config::resolve);
        assertTrue(fixture.attack());
        fixture.runReports();
        assertTrue(fixture.harness.flags.events().isEmpty());
    }

    @Test
    void queuedFlagIsDiscardedWhenTheAttackerDisconnects() throws Exception {
        Fixture fixture = new Fixture();
        assertTrue(fixture.attack());
        fixture.data.markDisconnecting();
        fixture.runReports();
        assertTrue(fixture.harness.flags.events().isEmpty());
    }

    @Test
    void bypassMutesFlagsButKeepsTheGameplayRule() {
        Fixture fixture = new Fixture();
        fixture.data.updateBypass(true);
        assertTrue(fixture.attack());
        assertTrue(fixture.reports.isEmpty());
    }

    @Test
    void interveningCobwebCoveringTheWholeHitboxBlocksMelee() {
        assertTrue(occluded(0.5, 65.62, 0.5, PLAYER, (x, y, z) -> x == 1 && y == 65 && z == 0));
    }

    @Test
    void adjacentWebsCanCoverAHitboxAcrossTheSeam() {
        BoundingBox target = new BoundingBox(2.7, 64.0, 0.7, 3.3, 65.8, 1.3);
        assertTrue(occluded(0.5, 65.62, 1.0, target,
                (x, y, z) -> x == 1 && y == 65 && (z == 0 || z == 1)));
    }

    @Test
    void visibleEdgeAllowsMeleeEvenIfTheCenterIsCovered() {
        assertFalse(occluded(0.5, 65.62, 0.96, VISIBLE_EDGE, (x, y, z) -> x == 1 && y == 65 && z == 0));
    }

    @Test
    void unavailableCellCannotCompleteCover() {
        BoundingBox target = new BoundingBox(18.7, 64.0, 15.7, 19.3, 65.8, 16.3);
        // Two cells in the web layer would be needed; the chunk at z >= 16 cannot be read.
        assertFalse(occluded(16.5, 65.62, 16.0, target, (x, y, z) -> x == 17 && y == 65 && z == 15));
    }

    @Test
    void sameCellAsEyeOrBeyondTargetIsNotInterveningCover() {
        assertFalse(occluded(0.5, 65.62, 0.5, PLAYER, (x, y, z) -> x == 0 || x == 4 || x == -1));
    }

    @Test
    void coverWorksAlongOtherAxesAndInTheNegativeDirection() {
        BoundingBox north = new BoundingBox(0.2, 64.0, -3.3, 0.8, 65.8, -2.7);
        assertTrue(occluded(0.5, 65.62, -0.5, north, (x, y, z) -> x == 0 && y == 65 && z == -2));
        BoundingBox above = new BoundingBox(0.2, 67.0, 0.2, 0.8, 68.8, 0.8);
        assertTrue(occluded(0.5, 65.62, 0.5, above, (x, y, z) -> x == 0 && y == 66 && z == 0));
    }

    private static final class Fixture {
        private final UUID uuid = UUID.randomUUID();
        private final List<Runnable> reports = new ArrayList<>();
        private final TestContexts.Harness harness;
        private final PlayerData data;
        private final CobwebCombatListener listener;
        private double eyeZ = 0.5;
        private BoundingBox box = PLAYER;
        private boolean chunkLoaded = true;
        private boolean chunkOwned = true;

        private final Block web = block(Material.COBWEB);
        private final Block air = block(Material.AIR);
        private final World world = stub(World.class, (method, args) -> switch (method) {
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            case "isChunkLoaded" -> {
                assertTrue(chunkOwned, "must not read chunks in another region");
                yield chunkLoaded;
            }
            case "getBlockAt" -> {
                assertTrue(chunkLoaded && chunkOwned, "must not load chunks or read outside the region");
                yield (int) args[0] == 1 && (int) args[1] == 65 && (int) args[2] == 0 ? web : air;
            }
            default -> throw new AssertionError(method);
        });
        private final Player attacker = stub(Player.class, (method, args) -> switch (method) {
            case "getUniqueId" -> uuid;
            case "getWorld" -> world;
            case "getEyeLocation" -> new Location(world, 0.5, 65.62, eyeZ);
            default -> throw new AssertionError(method);
        });
        private final Entity target = stub(Entity.class, (method, args) -> switch (method) {
            case "getWorld" -> world;
            case "getBoundingBox" -> box;
            case "getEntityId" -> TARGET_ID;
            default -> throw new AssertionError(method);
        });

        private Fixture() {
            ConfigSnapshot config = SettingsParser.parse(Configs.bundledConfig());
            harness = TestContexts.builder().settings(config.global())
                    .check(CobwebCoverCheck.DESCRIPTOR, CobwebCoverCheck::new).build();
            harness.registry.applySettings(config::resolve);
            data = PlayerData.create(harness.context, uuid, "Steve", ClientVersion.V_1_21_4, new PacketTransport() {
                @Override
                public void runOnOwnerThread(Runnable task) {
                    reports.add(task);
                }

                @Override
                public boolean sendMarker(int markerId) {
                    throw new AssertionError("unexpected marker");
                }

                @Override
                public void send(PacketWrapper<?> packet) {
                    throw new AssertionError("unexpected packet");
                }

                @Override
                public void close() {
                    throw new AssertionError("unexpected disconnect");
                }
            });
            data.attach(attacker);
            Server server = stub(Server.class, (method, args) -> {
                assertEquals("isOwnedByCurrentRegion", method);
                return args.length != 3 || chunkOwned;
            });
            listener = new CobwebCombatListener(server, () -> harness.context.settings().blockAttacksThroughCobwebs(),
                    id -> uuid.equals(id) ? data : null);
        }

        private boolean attack() {
            PrePlayerAttackEntityEvent event = new PrePlayerAttackEntityEvent(attacker, target, true);
            listener.onAttack(event);
            return event.isCancelled();
        }

        @SuppressWarnings("deprecation") // The simplified damage event constructor needs no Bukkit server.
        private boolean damage(DamageCause cause) {
            DamageSource source = stub(DamageSource.class, (method, args) -> {
                throw new AssertionError(method);
            });
            EntityDamageByEntityEvent event = new EntityDamageByEntityEvent(attacker, target, cause, source, 1.0);
            listener.onMeleeDamage(event);
            return event.isCancelled();
        }

        private void runReports() throws Exception {
            FutureTask<Void> task = new FutureTask<>(() -> {
                data.claimOwnerThread();
                reports.forEach(Runnable::run);
            }, null);
            Thread.startVirtualThread(task);
            task.get(5, TimeUnit.SECONDS);
            reports.clear();
        }
    }

    private static Block block(Material material) {
        return stub(Block.class, (method, args) -> {
            assertEquals("getType", method);
            return material;
        });
    }

    private static <T> T stub(Class<T> type, BiFunction<String, Object[], Object> methods) {
        Thread region = Thread.currentThread();
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            assertSame(region, Thread.currentThread(), () -> "Bukkit call off the region thread: " + method.getName());
            return switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "test " + type.getSimpleName();
                default -> methods.apply(method.getName(), args);
            };
        }));
    }
}
