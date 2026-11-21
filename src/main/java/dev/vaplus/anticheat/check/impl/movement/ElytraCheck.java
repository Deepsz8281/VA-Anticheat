package dev.vaplus.anticheat.check.impl.movement;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPlayerInventory;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;
import dev.vaplus.anticheat.check.BlockCheck;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.OutboundPacketCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.AttributeState;
import dev.vaplus.anticheat.player.state.EffectState;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.TrackedEffect;
import dev.vaplus.anticheat.player.state.VelocityState;
import dev.vaplus.anticheat.world.BlockInteraction;
import dev.vaplus.anticheat.world.mirror.BlockProperties;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.Arrays;
import java.util.List;

/**
 * Elytra (ElytraFly): gliding that vanilla glide physics cannot produce without a boost.
 *
 * <p>Vanilla glide tick (client {@code LivingEntity} fall-flying travel, read from client code;
 * UNCONFIRMED against a capture): gravity is applied as {@code g × (-1 + 0.75 cos²(pitch))}, so the
 * vertical motion always loses at least {@code 0.25 g} per tick; lift (the only upward term apart from
 * pulling up) only exists while the player is already moving and costs horizontal speed; all motion is
 * damped by 0.99/0.98 per tick. Two consequences are judged, only while the server has acknowledged
 * the gliding pose and only in known free air:
 * <ul>
 *   <li><b>hover</b> — {@code hover-ticks} consecutive ticks with almost no movement at all
 *       ({@code |dy| <= hover-vertical}, horizontal {@code <= hover-horizontal} per tick). Gravity
 *       accelerates a stationary glider downward every tick.</li>
 *   <li><b>climb</b> — {@code climb-ticks} consecutive ticks without descending ({@code dy >= 0}).
 *       Climbing (pulling up) converts horizontal speed into height and loses at least 1% speed per
 *       tick to drag, so a pull-up from any dive ends in a descent long before that.</li>
 * </ul>
 *
 * <p>Why legit play does not trigger it: any item use (firework rockets, wind charges, tridents) and
 * any server velocity suspend judging for {@code boost-grace-ticks} (a rocket lasts at most about
 * 51 ticks); ceilings, walls, liquids, climbables, special blocks and unknown blocks around the
 * player reset the streaks; levitation, slow falling, pending effects, flight, vehicles and
 * creative/spectator (category exemption) are skipped.
 *
 * <p><b>prediction</b> (ElytraFly, ElytraBoost): gliding has no player input, so the next movement
 * is fully determined by the previous movement, the look direction the client sent with the packet
 * and gravity ({@link GlidePhysics}). Every gliding tick in free air with a known previous movement
 * is predicted. The prediction is a shadow glide: vanilla physics continued from an anchor (the real
 * movement, re-anchored every {@code SHADOW_TICKS}), so a hack that adds only a little per tick still
 * drifts away. A 3D difference above {@code max-offset} adds 1 to a score that decays by 5% per
 * judged tick and re-anchors the shadow; {@code prediction-score} triggers a violation. Fly hacks that set their own speed and
 * client-side boosts (a fake rocket that only exists on the client) both leave the physics at once.
 * A real rocket is only accepted when the <em>server</em> spawned a firework within
 * {@code ROCKET_RADIUS} blocks of the player; prediction pauses while it exists and for
 * {@code ROCKET_AFTER_TICKS} after it is destroyed. An item use alone only pauses prediction for
 * {@code USE_GRACE_TICKS} (the spawn packet follows the use), so sending use packets buys nothing.
 *
 * <p>Known bypasses: hacks that only climb for less than {@code climb-ticks} and stay within
 * {@code max-offset} of vanilla physics. All numbers are TUNING values. Experimental.
 *
 * <p>Glide starts ({@code START_FLYING_WITH_ELYTRA}) a vanilla client cannot send (Grim ElytraA-I):
 * <ul>
 *   <li>{@code start-gliding} (A): while the acknowledged gliding pose is still on and the player has
 *       not touched the ground since it started.</li>
 *   <li>{@code start-jump} (B, 1.21.2+): vanilla starts gliding on the tick the jump key goes down, so
 *       jump must have been released before and be held at the end of that tick.</li>
 *   <li>{@code start-frequency} (C, 1.21.2+): two starts within two client ticks.</li>
 *   <li>{@code start-no-elytra} (D): no armor slot holds a usable glider. Only judged while every armor
 *       slot was last set by the server and acknowledged; any own inventory click or item use makes
 *       the slots unknown until the server sends them again.</li>
 *   <li>{@code start-flying} (E), {@code start-ground} (F), {@code start-levitation} (G),
 *       {@code start-vehicle} (H), {@code start-water} (I): the client itself refuses to start gliding
 *       while flying, on the ground (its last claim), with levitation, as a passenger or in water.</li>
 * </ul>
 * A, D, E, G, H and I need a repeat here (our pose and inventory model is not Grim's).
 */
public final class ElytraCheck extends Check implements PositionCheck, BlockCheck, PacketCheck,
        OutboundPacketCheck, ClientTickCheck {

    private static final byte SLOT_UNKNOWN = 0;
    private static final byte SLOT_GLIDER = 1;
    private static final byte SLOT_NONE = 2;
    /** Window 0 armor slots 5..8 (head to feet). */
    private static final int FIRST_ARMOR_SLOT = 5;
    /** Player inventory index of the head slot (1.21.2+ set-player-inventory packet), feet is 36. */
    private static final int HEAD_INVENTORY_INDEX = 39;

    public static final int DEFAULT_HOVER_TICKS = 20;
    public static final double DEFAULT_HOVER_VERTICAL = 0.005;
    public static final double DEFAULT_HOVER_HORIZONTAL = 0.05;
    public static final int DEFAULT_CLIMB_TICKS = 100;
    public static final int DEFAULT_BOOST_GRACE_TICKS = 80;
    /** TUNING: 3D blocks per tick the movement may differ from the predicted glide. */
    public static final double DEFAULT_MAX_OFFSET = 0.03;
    /** TUNING: decayed count of offending ticks that is one violation. */
    public static final double DEFAULT_PREDICTION_SCORE = 5.0;
    /** Fireworks spawned this close to the player count as its rocket. */
    static final double ROCKET_RADIUS = 4.0;
    /** Ticks after the rocket was destroyed before prediction resumes (boost momentum, latency). */
    static final int ROCKET_AFTER_TICKS = 10;
    /** Ticks an item use pauses prediction while the server's rocket spawn is on its way. */
    static final int USE_GRACE_TICKS = 5;
    /** Gliding ticks before prediction starts (the start tick mixes ground and air physics). */
    static final int MIN_GLIDE_TICKS = 3;
    /** Ticks after which the shadow glide is re-anchored to the real movement (float drift). */
    static final int SHADOW_TICKS = 20;
    private static final double SCORE_DECAY = 0.95;
    /** Half the player width plus a margin for the free-air scan. */
    private static final double SCAN_REACH = 0.5;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("elytra", CheckCategory.MOVEMENT)
            .displayName("Elytra")
            .description("Gliding that hovers or keeps climbing without a boost")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.MOVEMENT)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(4.0)
                    .withSetbackVl(-1.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE, ExemptionCause.ABILITY_CHANGE,
                    ExemptionCause.ATTRIBUTE_CHANGE, ExemptionCause.VEHICLE, ExemptionCause.KNOCKBACK,
                    ExemptionCause.EXPLOSION, ExemptionCause.PORTAL, ExemptionCause.ELYTRA_BOOST,
                    ExemptionCause.WIND_CHARGE, ExemptionCause.RIPTIDE, ExemptionCause.BOUNCE,
                    ExemptionCause.LUNGE)
            .build();

    private final ComponentKey<WorldMirror> worldKey;
    private final ComponentKey<VelocityState> velocityKey;

    private int hoverTicksLimit = DEFAULT_HOVER_TICKS;
    private double hoverVertical = DEFAULT_HOVER_VERTICAL;
    private double hoverHorizontal = DEFAULT_HOVER_HORIZONTAL;
    private int climbTicksLimit = DEFAULT_CLIMB_TICKS;
    private int boostGraceTicks = DEFAULT_BOOST_GRACE_TICKS;

    private int hoverTicks;
    private int climbTicks;

    private boolean checkPrediction = true;
    private double maxOffset = DEFAULT_MAX_OFFSET;
    private double predictionScore = DEFAULT_PREDICTION_SCORE;
    private double score;
    /** Shadow glide: vanilla physics continued from the anchor, so small per-tick cheats accumulate. */
    private boolean shadowKnown;
    private double shadowX;
    private double shadowY;
    private double shadowZ;
    private int shadowAge;
    private int glideTicks;
    private int[] rockets = new int[4];
    private int rocketCount;
    private long rocketEndTick = Long.MIN_VALUE / 2;
    private long lastUseTick = Long.MIN_VALUE / 2;
    private final double[] predicted = new double[3];
    private long lastBoostTick = Long.MIN_VALUE;
    private long seenVelocities = -1L;

    private boolean checkStartGliding = true;
    private boolean checkStartJump = true;
    private boolean checkStartFrequency = true;
    private boolean checkStartNoElytra = true;
    private boolean checkStartFlying = true;
    private boolean checkStartGround = true;
    private boolean checkStartLevitation = true;
    private boolean checkStartVehicle = true;
    private boolean checkStartWater = true;

    private final byte[] armor = new byte[4];
    private final long[] armorEpoch = new long[4];
    private boolean groundedSinceGlide;
    private boolean glideThisTick;
    private boolean glideLastTick;
    private boolean glideAwaitingJump;

    public ElytraCheck(PlayerData player, ComponentKey<WorldMirror> worldKey, ComponentKey<VelocityState> velocityKey) {
        super(player, DESCRIPTOR);
        this.worldKey = worldKey;
        this.velocityKey = velocityKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        hoverTicksLimit = bounded(options.getInt("hover-ticks", DEFAULT_HOVER_TICKS), 5, 1200, DEFAULT_HOVER_TICKS);
        hoverVertical = MovementOptions.tolerance(options, "hover-vertical", DEFAULT_HOVER_VERTICAL);
        hoverHorizontal = MovementOptions.tolerance(options, "hover-horizontal", DEFAULT_HOVER_HORIZONTAL);
        climbTicksLimit = bounded(options.getInt("climb-ticks", DEFAULT_CLIMB_TICKS), 20, 6000, DEFAULT_CLIMB_TICKS);
        boostGraceTicks = bounded(options.getInt("boost-grace-ticks", DEFAULT_BOOST_GRACE_TICKS), 0, 1200,
                DEFAULT_BOOST_GRACE_TICKS);
        checkPrediction = options.getBoolean("check-prediction", true);
        maxOffset = MovementOptions.tolerance(options, "max-offset", DEFAULT_MAX_OFFSET);
        double scoreLimit = options.getDouble("prediction-score", DEFAULT_PREDICTION_SCORE);
        predictionScore = Double.isFinite(scoreLimit) && scoreLimit >= 1.0 && scoreLimit <= 100.0
                ? scoreLimit : DEFAULT_PREDICTION_SCORE;
        checkStartGliding = options.getBoolean("check-start-gliding", true);
        checkStartJump = options.getBoolean("check-start-jump", true);
        checkStartFrequency = options.getBoolean("check-start-frequency", true);
        checkStartNoElytra = options.getBoolean("check-start-no-elytra", true);
        checkStartFlying = options.getBoolean("check-start-flying", true);
        checkStartGround = options.getBoolean("check-start-ground", true);
        checkStartLevitation = options.getBoolean("check-start-levitation", true);
        checkStartVehicle = options.getBoolean("check-start-vehicle", true);
        checkStartWater = options.getBoolean("check-start-water", true);
    }

    private static int bounded(int value, int min, int max, int fallback) {
        return value >= min && value <= max ? value : fallback;
    }

    @Override
    protected void onReset() {
        streakReset();
        predictionReset();
        score = 0.0;
        rocketCount = 0;
        rocketEndTick = Long.MIN_VALUE / 2;
        lastUseTick = Long.MIN_VALUE / 2;
        lastBoostTick = Long.MIN_VALUE;
        seenVelocities = -1L;
        glideThisTick = false;
        glideLastTick = false;
        glideAwaitingJump = false;
        armorUnknown();
    }

    // ------------------------------------------------------------------ glide starts

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.ENTITY_ACTION) {
            if (new WrapperPlayClientEntityAction(event).getAction()
                    == WrapperPlayClientEntityAction.Action.START_FLYING_WITH_ELYTRA) {
                onGlideStart();
            }
        } else if (type == PacketType.Play.Client.CLICK_WINDOW
                || type == PacketType.Play.Client.CREATIVE_INVENTORY_ACTION) {
            armorUnknown();
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.SET_SLOT) {
            WrapperPlayServerSetSlot packet = new WrapperPlayServerSetSlot(event);
            int index = packet.getSlot() - FIRST_ARMOR_SLOT;
            if (packet.getWindowId() == 0 && index >= 0 && index < armor.length) {
                onArmor(index, glider(packet.getItem()), event.getTasksAfterSend());
            }
        } else if (type == PacketType.Play.Server.WINDOW_ITEMS) {
            WrapperPlayServerWindowItems packet = new WrapperPlayServerWindowItems(event);
            List<ItemStack> items = packet.getItems();
            if (packet.getWindowId() == 0 && items.size() > FIRST_ARMOR_SLOT + armor.length) {
                for (int i = 0; i < armor.length; i++) {
                    onArmor(i, glider(items.get(FIRST_ARMOR_SLOT + i)), event.getTasksAfterSend());
                }
            }
        } else if (type == PacketType.Play.Server.SET_PLAYER_INVENTORY) {
            WrapperPlayServerSetPlayerInventory packet = new WrapperPlayServerSetPlayerInventory(event);
            int index = HEAD_INVENTORY_INDEX - packet.getSlot();
            if (index >= 0 && index < armor.length) {
                onArmor(index, glider(packet.getStack()), event.getTasksAfterSend());
            }
        } else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity packet = new WrapperPlayServerSpawnEntity(event);
            if (packet.getEntityType() == EntityTypes.FIREWORK_ROCKET) {
                Vector3d position = packet.getPosition();
                onFireworkSpawn(packet.getEntityId(), position.getX(), position.getY(), position.getZ());
            }
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            if (rocketCount > 0) {
                for (int id : new WrapperPlayServerDestroyEntities(event).getEntityIds()) {
                    onEntityDestroyed(id);
                }
            }
        } else if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN) {
            armorUnknown();
            rocketCount = 0;
        }
    }

    /** Server spawned a firework; one near the player is (possibly) its rocket. */
    void onFireworkSpawn(int entityId, double x, double y, double z) {
        if (!player.movement().positionKnown()) {
            return;
        }
        double dx = x - player.movement().x();
        double dy = y - player.movement().y();
        double dz = z - player.movement().z();
        if (dx * dx + dy * dy + dz * dz > ROCKET_RADIUS * ROCKET_RADIUS) {
            return;
        }
        if (rocketCount == rockets.length) {
            rockets = Arrays.copyOf(rockets, rockets.length * 2);
        }
        rockets[rocketCount++] = entityId;
        predictionReset();
    }

    /** Server destroyed an entity; ends a tracked rocket. */
    void onEntityDestroyed(int entityId) {
        for (int i = 0; i < rocketCount; i++) {
            if (rockets[i] == entityId) {
                rockets[i] = rockets[--rocketCount];
                rocketEndTick = player.clientTicks();
                return;
            }
        }
    }

    /** A server-spawned rocket exists, ended moments ago, or an item use was just sent. */
    private boolean rocketBoosting(long now) {
        return rocketCount > 0 || now - rocketEndTick <= ROCKET_AFTER_TICKS || now - lastUseTick <= USE_GRACE_TICKS;
    }

    /** A usable glider: an elytra or an item with the glider component that is not about to break. */
    static boolean glider(ItemStack item) {
        if (item == null || item.isEmpty()) {
            return false;
        }
        boolean glider = item.getType() == ItemTypes.ELYTRA || item.hasComponent(ComponentTypes.GLIDER);
        return glider && !(item.isDamageableItem() && item.getDamageValue() >= item.getMaxDamage() - 1);
    }

    /**
     * Server-set armor slot. Losing a glider counts once the client acknowledged it; gaining one can
     * only end a judgement and applies at once.
     */
    void onArmor(int index, boolean glider, List<Runnable> tasksAfterSend) {
        long epoch = ++armorEpoch[index];
        if (glider) {
            armor[index] = SLOT_GLIDER;
            return;
        }
        if (armor[index] == SLOT_NONE) {
            return;
        }
        player.acks().bracket(tasksAfterSend, null, () -> {
            if (armorEpoch[index] == epoch) {
                armor[index] = SLOT_NONE;
            }
        });
    }

    /** The client changed its inventory itself: the armor slots are unknown until the server sends them. */
    void armorUnknown() {
        for (int i = 0; i < armor.length; i++) {
            armor[i] = SLOT_UNKNOWN;
            armorEpoch[i]++;
        }
    }

    private boolean noGlider() {
        for (byte slot : armor) {
            if (slot != SLOT_NONE) {
                return false;
            }
        }
        return true;
    }

    /** {@code START_FLYING_WITH_ELYTRA}; runs before the pipeline applies the packet. */
    void onGlideStart() {
        boolean tickEnd = player.tickEndMode();
        boolean frequent = glideThisTick || glideLastTick;
        glideThisTick = true;
        if (isExempt()) {
            return;
        }
        if (checkStartFrequency && tickEnd && frequent) {
            violation("start-frequency started gliding twice within two ticks");
            return;
        }
        if (checkStartJump && tickEnd && player.pose().inputKnown()) {
            if (player.pose().jump()) {
                violation("start-jump started gliding without releasing jump");
                return;
            }
            glideAwaitingJump = true;
        }
        if (checkStartGround && player.movement().positionKnown() && player.movement().onGround()
                && !player.vehicle().inVehicle()) {
            violation("start-ground started gliding on the ground");
            return;
        }
        String signal = null;
        if (checkStartGliding && player.pose().gliding() && !groundedSinceGlide) {
            signal = "start-gliding started gliding while already gliding";
        } else if (checkStartNoElytra && noGlider()) {
            signal = "start-no-elytra started gliding without a glider";
        } else if (checkStartFlying && player.abilities().flying()) {
            signal = "start-flying started gliding while flying";
        } else if (checkStartLevitation && player.effects().has(TrackedEffect.LEVITATION)
                && !player.effects().anyPending()) {
            signal = "start-levitation started gliding with levitation";
        } else if (checkStartVehicle && player.vehicle().inVehicle()) {
            signal = "start-vehicle started gliding as a passenger";
        } else if (checkStartWater && inWater()) {
            signal = "start-water started gliding in water";
        }
        if (signal != null && raiseBuffer(1.0)) {
            violation(signal);
            resetBuffer();
        }
    }

    @Override
    public void onClientTick() {
        if (glideAwaitingJump && !player.pose().jump() && !isExempt()) {
            violation("start-jump started gliding without pressing jump");
        }
        glideAwaitingJump = false;
        glideLastTick = glideThisTick;
        glideThisTick = false;
    }

    /** The water block at the feet: the player box touches water whatever its level. */
    private boolean inWater() {
        if (!player.movement().positionKnown()) {
            return false;
        }
        double y = player.movement().y();
        int bx = (int) Math.floor(player.movement().x());
        int by = (int) Math.floor(y);
        int bz = (int) Math.floor(player.movement().z());
        WorldMirror world = player.component(worldKey);
        if (y - by > 0.1 || world.pending().intersects(bx, by, bz, bx, by, bz)) {
            return false;
        }
        BlockSnapshot block = world.getBlock(bx, by, bz);
        return block.known() && block.properties().liquid() == BlockProperties.Liquid.WATER;
    }

    @Override
    public void onBlockInteraction(BlockInteraction interaction) {
        if (interaction.kind() == BlockInteraction.Kind.USE_ITEM || interaction.kind() == BlockInteraction.Kind.PLACE) {
            // right-clicking may equip a glider from the hand
            armorUnknown();
            // Rockets are used from the hand (USE_ITEM) or against a block; both may boost.
            lastBoostTick = player.clientTicks();
            lastUseTick = player.clientTicks();
            streakReset();
        }
    }

    @Override
    public void onPosition(MovementUpdate update) {
        if (!player.pose().gliding()) {
            groundedSinceGlide = false;
        } else if (update.toGround() || player.vehicle().inVehicle()) {
            groundedSinceGlide = true;
        }
        long now = player.clientTicks();
        long registered = player.component(velocityKey).registered();
        if (seenVelocities >= 0 && registered != seenVelocities) {
            lastBoostTick = now;
        }
        seenVelocities = registered;
        if (!update.positionChanged() || update.firstPosition() || update.teleport()) {
            streakReset();
            predictionReset();
            return;
        }
        boolean free = glidingPhysics() && freeAir(update);
        if (checkPrediction) {
            predict(update, now, free);
        }
        if (!free || !judgeable(now)) {
            streakReset();
            return;
        }
        int ticks = Math.max(1, update.elapsedTicks());
        judge(ticks, update.deltaY(), update.horizontalDistance());
    }

    /** Pure glide physics apply: gliding, no exemption, no flight, vehicle, levitation or server velocity. */
    private boolean glidingPhysics() {
        if (isExempt() || !player.pose().gliding() || player.abilities().flying() || player.vehicle().inVehicle()) {
            return false;
        }
        EffectState effects = player.effects();
        return !effects.has(TrackedEffect.LEVITATION) && !effects.anyPending() && !player.attributes().pending()
                && player.component(velocityKey).size() == 0;
    }

    private void predict(MovementUpdate update, long now, boolean free) {
        boolean usable = free && update.elapsedTicks() <= 1 && player.movement().rotationKnown()
                && !rocketBoosting(now);
        if (!usable) {
            predictionReset();
            return;
        }
        double dx = update.deltaX();
        double dy = update.deltaY();
        double dz = update.deltaZ();
        glideTicks++;
        if (shadowKnown && glideTicks > MIN_GLIDE_TICKS) {
            GlidePhysics.next(shadowX, shadowY, shadowZ, player.movement().yaw(), player.movement().pitch(),
                    gravity(shadowY), predicted);
            boolean offending = judgePrediction(dx - predicted[0], dy - predicted[1], dz - predicted[2]);
            if (!offending && ++shadowAge < SHADOW_TICKS) {
                shadowX = predicted[0];
                shadowY = predicted[1];
                shadowZ = predicted[2];
                return;
            }
        }
        shadowKnown = true;
        shadowAge = 0;
        shadowX = dx;
        shadowY = dy;
        shadowZ = dz;
    }

    /** Decision logic on primitives (tests): difference between the actual and the predicted glide movement. */
    boolean judgePrediction(double offsetX, double offsetY, double offsetZ) {
        double offset = Math.sqrt(offsetX * offsetX + offsetY * offsetY + offsetZ * offsetZ);
        score *= SCORE_DECAY;
        if (offset <= maxOffset) {
            return false;
        }
        score += 1.0;
        if (debugging()) {
            debug("prediction offset=" + MovementOptions.number(offset) + " score=" + MovementOptions.number(score));
        }
        if (score >= predictionScore) {
            score = 0.0;
            if (raiseBuffer(1.0)) {
                violation("prediction offset=" + MovementOptions.number(offset)
                        + " dx=" + MovementOptions.number(offsetX)
                        + " dy=" + MovementOptions.number(offsetY)
                        + " dz=" + MovementOptions.number(offsetZ));
            }
        }
        return true;
    }

    /** Effective gravity: the attribute; 0.01 with Slow Falling while not rising. */
    private double gravity(double vy) {
        double gravity = player.attributes().value(AttributeState.GRAVITY);
        if (player.effects().has(TrackedEffect.SLOW_FALLING) && vy <= 0.0) {
            gravity = Math.min(gravity, dev.vaplus.anticheat.simulation.PhysicsConstants.SLOW_FALLING_GRAVITY);
        }
        return gravity;
    }

    private void predictionReset() {
        shadowKnown = false;
        shadowAge = 0;
        glideTicks = 0;
    }

    /** Decision logic on primitives (tests): one judgeable gliding packet in free air. */
    void judge(int ticks, double dy, double horizontal) {
        boolean hovering = Math.abs(dy) <= hoverVertical * ticks && horizontal <= hoverHorizontal * ticks;
        hoverTicks = hovering ? hoverTicks + ticks : 0;
        climbTicks = dy >= 0.0 ? climbTicks + ticks : 0;
        String signal = null;
        if (hoverTicks > hoverTicksLimit) {
            signal = "hover ticks=" + hoverTicks;
            hoverTicks = 0;
        } else if (climbTicks > climbTicksLimit) {
            signal = "climb ticks=" + climbTicks;
            climbTicks = 0;
        }
        if (signal == null) {
            if (dy < 0.0) {
                lowerBuffer();
            }
            return;
        }
        if (debugging()) {
            debug(signal + " dy=" + MovementOptions.number(dy) + " buffer=" + MovementOptions.number(buffer()));
        }
        if (raiseBuffer(1.0)) {
            violation(signal + " dy=" + MovementOptions.number(dy)
                    + " horizontal=" + MovementOptions.number(horizontal));
        }
    }

    private boolean judgeable(long now) {
        if (isExempt() || !player.pose().gliding()) {
            return false;
        }
        if (lastBoostTick != Long.MIN_VALUE && now - lastBoostTick <= boostGraceTicks) {
            return false;
        }
        if (player.abilities().flying() || player.vehicle().inVehicle()) {
            return false;
        }
        EffectState effects = player.effects();
        return !effects.has(TrackedEffect.LEVITATION) && !effects.has(TrackedEffect.SLOW_FALLING)
                && !effects.anyPending() && !player.attributes().pending()
                && player.component(velocityKey).size() == 0;
    }

    /** Known, collision-free, non-liquid, non-special blocks from one below the feet to above the head. */
    private boolean freeAir(MovementUpdate update) {
        WorldMirror world = player.component(worldKey);
        double x = update.toX();
        double y = update.toY();
        double z = update.toZ();
        int x0 = (int) Math.floor(x - SCAN_REACH);
        int x1 = (int) Math.floor(x + SCAN_REACH);
        int z0 = (int) Math.floor(z - SCAN_REACH);
        int z1 = (int) Math.floor(z + SCAN_REACH);
        int y0 = (int) Math.floor(y) - 1;
        int y1 = (int) Math.floor(y + 2.0);
        if (world.pending().intersects(x0, y0, z0, x1, y1, z1)) {
            return false;
        }
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                for (int by = y0; by <= y1; by++) {
                    BlockSnapshot block = world.getBlock(bx, by, bz);
                    if (!block.known()) {
                        return false;
                    }
                    BlockProperties properties = block.properties();
                    if (properties.collision() != BlockProperties.Collision.EMPTY
                            || properties.liquid() != BlockProperties.Liquid.NONE
                            || properties.climbable() || !properties.flags().isEmpty()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void streakReset() {
        hoverTicks = 0;
        climbTicks = 0;
    }
}
