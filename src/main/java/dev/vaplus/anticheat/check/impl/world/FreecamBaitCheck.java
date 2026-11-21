package dev.vaplus.anticheat.check.impl.world;

import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import dev.vaplus.anticheat.check.BlockCheck;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.PositionCheck;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.movement.MovementUpdate;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.world.BlockInteraction;
import dev.vaplus.anticheat.world.BlockSight;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.ColumnStorage;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.SplittableRandom;
import java.util.function.ToIntFunction;

/**
 * Freecam bait (honeypot): a fake block, by default a chest, sent only to one suspicious player and
 * buried deep inside solid terrain, where nobody can see it without looking through walls.
 *
 * <p>The bait is placed at a random position {@code min-distance}..{@code max-distance} blocks from
 * the player's eye. Every block within {@code shell} blocks of it (Chebyshev distance) has to be
 * mirrored and opaque, so no cave, tunnel or window exposes it. The server keeps the real block; only
 * this client receives the fake {@code BLOCK_CHANGE}. A freecam, ESP or x-ray user sees a chest in
 * the middle of stone, a vanilla client never does. The bait counts as found when the player
 * <ul>
 *   <li>starts digging it or clicks it ({@code DIG_START}/{@code PLACE} on its position), or</li>
 *   <li>gets within {@code approach-distance} of its center. The shell guarantees that this requires
 *       digging straight towards it through at least {@code shell} blocks of rock.</li>
 * </ul>
 * After {@code lifetime-ticks}, on a hit, on exemption or once the server changes the block itself,
 * the real block is sent back. A hit raises the buffer by 1 and immediately places a follow-up bait,
 * so with the default buffer limit a player needs to find two independent baits before an alert.
 * A legitimate miner who digs randomly reaches a random point inside rock 6-16 blocks away within
 * 30 seconds well below 1% of the time per bait; two in a row is far rarer still.
 *
 * <p>The check never places a bait on its own: {@link FreecamPatternCheck} calls {@link #arm} when it
 * sees the freecam pattern (frozen body plus activity, or input without movement). The check is
 * experimental; all numbers are TUNING values.
 */
public final class FreecamBaitCheck extends Check implements ClientTickCheck, PositionCheck, BlockCheck {

    /** Sends one block change to one player. Replaced in tests. */
    @FunctionalInterface
    public interface BlockSender {
        void send(PlayerData player, int x, int y, int z, int stateId);
    }

    /** Production sender: a plain {@code BLOCK_CHANGE} through the player's connection. */
    public static final BlockSender PACKET_SENDER = (player, x, y, z, stateId) ->
            player.transport().send(new WrapperPlayServerBlockChange(new Vector3i(x, y, z), stateId));

    public static final double DEFAULT_MIN_DISTANCE = 6.0;
    public static final double DEFAULT_MAX_DISTANCE = 16.0;
    public static final int DEFAULT_SHELL = 2;
    public static final double DEFAULT_APPROACH_DISTANCE = 2.0;
    public static final int DEFAULT_LIFETIME_TICKS = 600;
    public static final int DEFAULT_COOLDOWN_TICKS = 1200;
    public static final int DEFAULT_ATTEMPTS = 48;
    public static final String DEFAULT_BAIT_BLOCK = "chest";
    /** A larger jump in one position packet is a teleport the pipeline did not see; the bait is dropped. */
    static final double MAX_STEP = 8.0;
    /** How often (client ticks) the mirror is checked for a server-side change of the bait position. */
    static final int VALIDATE_INTERVAL = 20;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("freecam-bait", CheckCategory.WORLD)
            .displayName("FreecamBait")
            .description("Digs towards fake blocks that are only visible through walls")
            .experimental(true)
            .defaults(CheckDefaults.of(CheckCategory.WORLD)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.25)
                    .withBufferMax(4.0))
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.GAMEMODE_CHANGE)
            .build();

    private final ComponentKey<WorldMirror> worldKey;
    private final ToIntFunction<String> stateResolver;
    private final BlockSender sender;
    private SplittableRandom random;

    private double minDistance = DEFAULT_MIN_DISTANCE;
    private double maxDistance = DEFAULT_MAX_DISTANCE;
    private int shell = DEFAULT_SHELL;
    private double approachDistance = DEFAULT_APPROACH_DISTANCE;
    private int lifetimeTicks = DEFAULT_LIFETIME_TICKS;
    private int cooldownTicks = DEFAULT_COOLDOWN_TICKS;
    private int attempts = DEFAULT_ATTEMPTS;
    private boolean followUp = true;
    private String baitBlock = DEFAULT_BAIT_BLOCK;
    private String resolvedBlock;
    private int baitStateId = -1;

    private boolean active;
    private int baitX;
    private int baitY;
    private int baitZ;
    private int originalStateId;
    private int age;
    private double startDistance;
    private double closestDistance;
    private String armReason = "";
    private long lastArmTick = Long.MIN_VALUE / 2;
    private boolean followUpPending;
    private int hits;

    public FreecamBaitCheck(PlayerData player, ComponentKey<WorldMirror> worldKey,
                            ToIntFunction<String> stateResolver, BlockSender sender) {
        super(player, DESCRIPTOR);
        this.worldKey = worldKey;
        this.stateResolver = stateResolver;
        this.sender = sender;
        this.random = new SplittableRandom(player.uuid().getLeastSignificantBits() ^ System.nanoTime());
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        minDistance = VisibilityOptions.positive(options, "min-distance", DEFAULT_MIN_DISTANCE);
        maxDistance = VisibilityOptions.positive(options, "max-distance", DEFAULT_MAX_DISTANCE);
        if (maxDistance <= minDistance) {
            minDistance = DEFAULT_MIN_DISTANCE;
            maxDistance = DEFAULT_MAX_DISTANCE;
        }
        shell = Math.min(4, VisibilityOptions.atLeast(options, "shell", DEFAULT_SHELL, 1));
        approachDistance = VisibilityOptions.positive(options, "approach-distance", DEFAULT_APPROACH_DISTANCE);
        lifetimeTicks = VisibilityOptions.atLeast(options, "lifetime-ticks", DEFAULT_LIFETIME_TICKS, 20);
        cooldownTicks = VisibilityOptions.atLeast(options, "cooldown-ticks", DEFAULT_COOLDOWN_TICKS, 0);
        attempts = Math.min(512, VisibilityOptions.atLeast(options, "attempts", DEFAULT_ATTEMPTS, 1));
        followUp = options.getBoolean("follow-up", true);
        String block = options.getString("bait-block", DEFAULT_BAIT_BLOCK);
        baitBlock = block == null || block.isBlank() ? DEFAULT_BAIT_BLOCK : block.trim();
    }

    @Override
    protected void onReset() {
        // Respawn / world change: the client dropped its chunks, there is nothing to restore.
        active = false;
        followUpPending = false;
    }

    /**
     * Places a bait for this player if none is active, the cooldown has passed and a buried position
     * exists near the player.
     *
     * @return {@code true} if a bait was sent
     */
    public boolean arm(String reason) {
        return arm(reason, false);
    }

    private boolean arm(String reason, boolean followUpArm) {
        if (active || !enabled() || isExempt() || player.bypassing()) {
            return false;
        }
        long now = player.clientTicks();
        if (!followUpArm && now - lastArmTick < cooldownTicks) {
            return false;
        }
        MovementState movement = player.movement();
        if (!movement.positionKnown()) {
            return false;
        }
        int stateId = baitState();
        if (stateId < 0) {
            return false;
        }
        WorldMirror world = player.component(worldKey);
        double eyeX = movement.x();
        double eyeY = movement.y() + FreecamCheck.STANDING_EYE_HEIGHT;
        double eyeZ = movement.z();
        for (int i = 0; i < attempts; i++) {
            int x = (int) Math.floor(eyeX + random.nextDouble(-maxDistance, maxDistance));
            int y = (int) Math.floor(eyeY + random.nextDouble(-maxDistance, maxDistance));
            int z = (int) Math.floor(eyeZ + random.nextDouble(-maxDistance, maxDistance));
            double distance = distance(eyeX, eyeY, eyeZ, x, y, z);
            if (distance < minDistance || distance > maxDistance) {
                continue;
            }
            if (!buried(world, x, y, z)) {
                continue;
            }
            int original = world.stateId(x, y, z);
            if (original == ColumnStorage.UNKNOWN_STATE || original == stateId) {
                continue;
            }
            active = true;
            baitX = x;
            baitY = y;
            baitZ = z;
            originalStateId = original;
            age = 0;
            startDistance = distance;
            closestDistance = distance;
            armReason = reason != null ? reason : "";
            lastArmTick = now;
            sender.send(player, x, y, z, stateId);
            if (debugging()) {
                debug("bait placed pos=" + x + "," + y + "," + z + " distance=" + VisibilityOptions.number(distance)
                        + " reason=" + armReason + (followUpArm ? " follow-up" : ""));
            }
            return true;
        }
        if (debugging()) {
            debug("no buried position found reason=" + reason);
        }
        return false;
    }

    @Override
    public void onClientTick() {
        if (!active) {
            if (followUpPending) {
                followUpPending = false;
                arm("follow-up", true);
            }
            return;
        }
        if (isExempt() || player.bypassing()) {
            restore("exempt");
            return;
        }
        age++;
        if (age % VALIDATE_INTERVAL == 0) {
            int current = player.component(worldKey).stateId(baitX, baitY, baitZ);
            if (current != originalStateId && current != baitStateId) {
                // The server changed the block itself; the client already shows the real state.
                active = false;
                if (debugging()) {
                    debug("bait overwritten by the server");
                }
                return;
            }
        }
        if (age >= lifetimeTicks) {
            restore("expired");
            lowerBuffer();
        }
    }

    @Override
    public void onPosition(MovementUpdate update) {
        if (!active) {
            return;
        }
        if (update.teleport() || Math.abs(update.deltaX()) + Math.abs(update.deltaY()) + Math.abs(update.deltaZ()) > MAX_STEP) {
            restore("teleport");
            return;
        }
        double eyeY = update.toY() + (player.pose().sneaking()
                ? FreecamCheck.SNEAKING_EYE_HEIGHT : FreecamCheck.STANDING_EYE_HEIGHT);
        double distance = distance(update.toX(), eyeY, update.toZ(), baitX, baitY, baitZ);
        if (distance < closestDistance) {
            closestDistance = distance;
        }
        if (distance <= approachDistance) {
            hit("approach distance=" + VisibilityOptions.number(distance));
        }
    }

    @Override
    public void onBlockInteraction(BlockInteraction interaction) {
        if (!active || !interaction.hasBlock()) {
            return;
        }
        BlockInteraction.Kind kind = interaction.kind();
        if (kind != BlockInteraction.Kind.DIG_START && kind != BlockInteraction.Kind.PLACE) {
            return;
        }
        if (interaction.blockX() == baitX && interaction.blockY() == baitY && interaction.blockZ() == baitZ) {
            hit("interact kind=" + kind);
        }
    }

    private void hit(String how) {
        String details = how
                + " pos=" + baitX + "," + baitY + "," + baitZ
                + " start=" + VisibilityOptions.number(startDistance)
                + " ticks=" + age
                + " reason=" + armReason;
        restore("hit");
        hits++;
        if (debugging()) {
            debug("bait found " + details + " buffer=" + VisibilityOptions.number(buffer()));
        }
        if (raiseBuffer(1.0)) {
            violation(details);
            resetBuffer();
        } else if (followUp) {
            followUpPending = true;
        }
    }

    private void restore(String why) {
        if (!active) {
            return;
        }
        active = false;
        sender.send(player, baitX, baitY, baitZ, originalStateId);
        if (debugging() && !"hit".equals(why)) {
            debug("bait removed (" + why + ") closest=" + VisibilityOptions.number(closestDistance));
        }
    }

    /** Every block within {@link #shell} of the position is mirrored and opaque. */
    private boolean buried(WorldMirror world, int x, int y, int z) {
        for (int dx = -shell; dx <= shell; dx++) {
            for (int dy = -shell; dy <= shell; dy++) {
                for (int dz = -shell; dz <= shell; dz++) {
                    BlockSnapshot block = world.getBlock(x + dx, y + dy, z + dz);
                    if (!block.known() || !BlockSight.obscures(block)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private int baitState() {
        if (!baitBlock.equals(resolvedBlock)) {
            resolvedBlock = baitBlock;
            int id;
            try {
                id = stateResolver.applyAsInt(baitBlock);
            } catch (RuntimeException | LinkageError failure) {
                id = -1;
            }
            baitStateId = id;
        }
        return baitStateId;
    }

    private static double distance(double eyeX, double eyeY, double eyeZ, int x, int y, int z) {
        double dx = x + 0.5 - eyeX;
        double dy = y + 0.5 - eyeY;
        double dz = z + 0.5 - eyeZ;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Tests: deterministic placement. */
    void seed(long seed) {
        this.random = new SplittableRandom(seed);
    }

    /** Whether a bait is currently placed (tests, diagnostics). */
    public boolean active() {
        return active;
    }

    public int baitX() {
        return baitX;
    }

    public int baitY() {
        return baitY;
    }

    public int baitZ() {
        return baitZ;
    }

    /** Baits found in this session (tests, diagnostics). */
    public int hits() {
        return hits;
    }
}
