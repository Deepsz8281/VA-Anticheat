package dev.vaplus.anticheat.check.impl.world;

import com.github.retrooper.packetevents.protocol.world.BlockFace;
import dev.vaplus.anticheat.check.BlockCheck;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;
import dev.vaplus.anticheat.player.state.TrackedEffect;
import dev.vaplus.anticheat.module.ComponentKey;
import dev.vaplus.anticheat.world.BlockInteraction;
import dev.vaplus.anticheat.world.mirror.BlockProperties;
import dev.vaplus.anticheat.world.mirror.BlockSnapshot;
import dev.vaplus.anticheat.world.mirror.WorldMirror;

import java.util.Locale;

/**
 * Tower: building straight up faster than jumping allows.
 *
 * <p>A tower placement puts a block on the top face of the block under the player's feet block, i.e.
 * directly below the player. Vanilla can only climb its own pillar by jumping: the jump (0.42 b/t,
 * gravity 0.08, drag 0.98) reaches one block after 3 ticks and lands on the new block after about 7,
 * so consecutive pillar blocks are at least about 7 ticks apart (Jump Boost raises the arc and makes
 * the landing later, not earlier). Tower modules fake the jump and place every 2-4 ticks.
 *
 * <p>Each placement one block above the previous tower placement gives an interval; the average of the
 * last {@code samples} intervals below {@code min-average-ticks} is flagged.
 *
 * <p>Other ways up are faster than a jump: bubble columns, swimming up water, climbing ladders,
 * vines or scaffolding, bouncing. A placement only counts when the column around the player (from
 * the placed block up to the head, the hitbox's neighbour columns included) is known, certain and
 * contains no liquid, climbable or special block. Not judged while flying,
 * gliding, levitating, riding, or on clients without tick-end packets (1.21.2+ only).
 */
public final class TowerCheck extends Check implements BlockCheck {

    public static final int DEFAULT_SAMPLES = 5;
    public static final double DEFAULT_MIN_AVERAGE_TICKS = 5.5;
    /** Gaps longer than this break the pillar (walking off, pausing). */
    static final int MAX_GAP_TICKS = 40;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("tower", CheckCategory.WORLD)
            .displayName("Tower")
            .description("Pillaring straight up faster than jumping allows")
            .defaults(CheckDefaults.of(CheckCategory.WORLD)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.1)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT, ExemptionCause.ABILITY_CHANGE, ExemptionCause.ATTRIBUTE_CHANGE,
                    ExemptionCause.VEHICLE, ExemptionCause.KNOCKBACK, ExemptionCause.EXPLOSION,
                    ExemptionCause.WIND_CHARGE, ExemptionCause.RIPTIDE, ExemptionCause.BOUNCE)
            .build();

    private final ComponentKey<WorldMirror> worldKey;

    private int samples = DEFAULT_SAMPLES;
    private double minAverageTicks = DEFAULT_MIN_AVERAGE_TICKS;

    private boolean lastKnown;
    private int lastX;
    private int lastY;
    private int lastZ;
    private long lastTick;
    private int[] intervals = new int[DEFAULT_SAMPLES];
    private int count;
    private int head;

    public TowerCheck(PlayerData player, ComponentKey<WorldMirror> worldKey) {
        super(player, DESCRIPTOR);
        this.worldKey = worldKey;
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int n = options.getInt("samples", DEFAULT_SAMPLES);
        samples = n >= 3 && n <= 50 ? n : DEFAULT_SAMPLES;
        double min = options.getDouble("min-average-ticks", DEFAULT_MIN_AVERAGE_TICKS);
        minAverageTicks = Double.isFinite(min) && min >= 1.0 && min <= 20.0 ? min : DEFAULT_MIN_AVERAGE_TICKS;
        intervals = new int[samples];
        count = 0;
        head = 0;
    }

    @Override
    protected void onReset() {
        lastKnown = false;
        count = 0;
        head = 0;
    }

    @Override
    public void onBlockInteraction(BlockInteraction interaction) {
        if (interaction.kind() != BlockInteraction.Kind.PLACE || interaction.face() != BlockFace.UP
                || interaction.insideBlock()) {
            return;
        }
        MovementState movement = player.movement();
        if (!movement.positionKnown()) {
            return;
        }
        int feetX = (int) Math.floor(movement.x());
        int feetY = (int) Math.floor(movement.y() + 1.0e-6);
        int feetZ = (int) Math.floor(movement.z());
        onPlace(interaction.blockX(), interaction.blockY() + 1, interaction.blockZ(), feetX, feetY, feetZ);
    }

    /**
     * Primitive entry point (tests): a block placed at (x, y, z) while the feet were in block
     * (feetX, feetY, feetZ).
     */
    void onPlace(int x, int y, int z, int feetX, int feetY, int feetZ) {
        // directly below the feet, or in the feet block itself while the player is already above it
        boolean underPlayer = x == feetX && z == feetZ && (y == feetY - 1 || y == feetY);
        if (!underPlayer || !player.tickEndMode() || !judgeable() || !plainColumn(x, y, z)) {
            lastKnown = false;
            count = 0;
            return;
        }
        long tick = player.clientTicks();
        boolean continues = lastKnown && x == lastX && z == lastZ && y == lastY + 1
                && tick - lastTick <= MAX_GAP_TICKS;
        if (continues) {
            push((int) (tick - lastTick));
        } else {
            count = 0;
        }
        lastKnown = true;
        lastX = x;
        lastY = y;
        lastZ = z;
        lastTick = tick;
        if (count < samples) {
            return;
        }
        double average = 0.0;
        for (int i = 0; i < count; i++) {
            average += intervals[i];
        }
        average /= count;
        if (average >= minAverageTicks) {
            lowerBuffer();
            return;
        }
        String details = String.format(Locale.ROOT, "%d pillar blocks %.1f ticks apart on average (min %.1f)",
                count + 1, average, minAverageTicks);
        count = 0;
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }

    /**
     * Whether the 3x3 columns around the placed block, from one below it to two above the feet, are
     * known and hold nothing that lifts or carries a player (liquids, climbables, bounce or bubble
     * blocks). Without a world mirror (tests of the timing alone) nothing is excluded.
     */
    boolean plainColumn(int x, int y, int z) {
        if (worldKey == null) {
            return true;
        }
        WorldMirror world = player.component(worldKey);
        if (world.pending().intersects(x - 1, y - 1, z - 1, x + 1, y + 3, z + 1)) {
            return false;
        }
        for (int bx = x - 1; bx <= x + 1; bx++) {
            for (int bz = z - 1; bz <= z + 1; bz++) {
                for (int by = y - 1; by <= y + 3; by++) {
                    BlockSnapshot block = world.getBlock(bx, by, bz);
                    if (!block.known()) {
                        return false;
                    }
                    BlockProperties properties = block.properties();
                    if (properties.liquid() != BlockProperties.Liquid.NONE || properties.climbable()
                            || !properties.flags().isEmpty()) {
                        return false;
                    }
                    String key = block.key().value();
                    if (key.equals("minecraft:scaffolding") || key.equals("minecraft:powder_snow")
                            || key.endsWith("_vines") || key.endsWith("_vines_plant") || key.equals("minecraft:ladder")
                            || key.equals("minecraft:vine") || key.equals("minecraft:cobweb")) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void push(int interval) {
        intervals[head] = interval;
        head = (head + 1) % intervals.length;
        count = Math.min(intervals.length, count + 1);
    }

    private boolean judgeable() {
        return !isExempt() && !player.vehicle().inVehicle() && !player.abilities().flying()
                && !player.pose().gliding() && !player.effects().anyPending()
                && !player.effects().has(TrackedEffect.LEVITATION);
    }
}
