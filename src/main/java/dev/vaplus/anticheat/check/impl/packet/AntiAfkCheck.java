package dev.vaplus.anticheat.check.impl.packet;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import dev.vaplus.anticheat.check.Check;
import dev.vaplus.anticheat.check.CheckCategory;
import dev.vaplus.anticheat.check.CheckDefaults;
import dev.vaplus.anticheat.check.CheckDescriptor;
import dev.vaplus.anticheat.check.CheckOptions;
import dev.vaplus.anticheat.check.CheckSettings;
import dev.vaplus.anticheat.check.ClientTickCheck;
import dev.vaplus.anticheat.check.PacketCheck;
import dev.vaplus.anticheat.player.PlayerData;
import dev.vaplus.anticheat.player.state.ExemptionCause;
import dev.vaplus.anticheat.player.state.MovementState;

/**
 * AntiAFK: actions repeated with clock precision, as AFK bots and anti-AFK modules do.
 *
 * <ul>
 *   <li>{@code periodic}: {@code periodic-samples} intervals in a row between arm swings, or between
 *       jump key presses (1.21.2+ input packet), that are all exactly equal and at least
 *       {@code min-interval-ticks} long. Humans cannot repeat a pause of a second or more to the
 *       exact client tick over and over.</li>
 *   <li>{@code spin}: the yaw changes by the same non-zero amount (to {@link #SPIN_EPSILON} degrees)
 *       every client tick for {@code spin-ticks} ticks while the pitch stays put.</li>
 * </ul>
 * Not a cheat in the combat sense; servers that allow AFK machines can disable it. Experimental.
 */
public final class AntiAfkCheck extends Check implements PacketCheck, ClientTickCheck {

    public static final int DEFAULT_PERIODIC_SAMPLES = 10;
    public static final int DEFAULT_MIN_INTERVAL_TICKS = 20;
    public static final int DEFAULT_SPIN_TICKS = 200;
    static final double SPIN_EPSILON = 1.0e-3;
    static final double SPIN_MIN_DEGREES = 0.5;

    public static final CheckDescriptor DESCRIPTOR = CheckDescriptor.builder("antiafk", CheckCategory.PACKET)
            .displayName("AntiAFK")
            .description("Swings, jumps or rotations repeated with clock precision (AFK bots)")
            .defaults(CheckDefaults.of(CheckCategory.PACKET)
                    .withBufferLimit(1.0)
                    .withBufferDecay(0.05)
                    .withBufferMax(4.0))
            .experimental(true)
            .exemptWhile(ExemptionCause.JOIN, ExemptionCause.RESPAWN, ExemptionCause.WORLD_CHANGE,
                    ExemptionCause.TELEPORT)
            .build();

    private int periodicSamples = DEFAULT_PERIODIC_SAMPLES;
    private int minIntervalTicks = DEFAULT_MIN_INTERVAL_TICKS;
    private int spinTicks = DEFAULT_SPIN_TICKS;

    private final Rhythm swings = new Rhythm("swing");
    private final Rhythm jumps = new Rhythm("jump");
    private boolean jumpDown;

    private boolean yawKnown;
    private float lastYaw;
    private float lastPitch;
    private double lastDelta = Double.NaN;
    private int spinStreak;

    public AntiAfkCheck(PlayerData player) {
        super(player, DESCRIPTOR);
        onSettingsApplied(settings());
    }

    @Override
    protected void onSettingsApplied(CheckSettings settings) {
        CheckOptions options = settings.options();
        int samples = options.getInt("periodic-samples", DEFAULT_PERIODIC_SAMPLES);
        periodicSamples = samples >= 3 && samples <= 200 ? samples : DEFAULT_PERIODIC_SAMPLES;
        int interval = options.getInt("min-interval-ticks", DEFAULT_MIN_INTERVAL_TICKS);
        minIntervalTicks = interval >= 2 && interval <= 12_000 ? interval : DEFAULT_MIN_INTERVAL_TICKS;
        int spin = options.getInt("spin-ticks", DEFAULT_SPIN_TICKS);
        spinTicks = spin >= 20 && spin <= 72_000 ? spin : DEFAULT_SPIN_TICKS;
    }

    @Override
    protected void onReset() {
        swings.reset();
        jumps.reset();
        spinStreak = 0;
        yawKnown = false;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.ANIMATION) {
            onSwing();
        }
    }

    /** Primitive entry point (tests): an arm swing in the current client tick. */
    void onSwing() {
        swings.action(player.clientTicks());
    }

    @Override
    public void onClientTick() {
        boolean jump = player.pose().inputKnown() && player.pose().jump();
        if (jump && !jumpDown) {
            jumps.action(player.clientTicks());
        }
        jumpDown = jump;
        MovementState movement = player.movement();
        if (movement.rotationKnown()) {
            onRotation(movement.yaw(), movement.pitch());
        }
    }

    /** Primitive entry point (tests): the rotation at the end of a client tick. */
    void onRotation(float yaw, float pitch) {
        if (!yawKnown) {
            yawKnown = true;
            lastYaw = yaw;
            lastPitch = pitch;
            return;
        }
        double delta = yaw - lastYaw;
        boolean pitchStill = pitch == lastPitch;
        lastYaw = yaw;
        lastPitch = pitch;
        if (!pitchStill || Math.abs(delta) < SPIN_MIN_DEGREES || Double.isNaN(lastDelta)
                || Math.abs(delta - lastDelta) > SPIN_EPSILON) {
            lastDelta = delta;
            spinStreak = 0;
            return;
        }
        lastDelta = delta;
        if (++spinStreak >= spinTicks) {
            spinStreak = 0;
            flag("spin yaw turned by exactly " + String.format(java.util.Locale.ROOT, "%.3f", delta)
                    + " degrees every tick for " + spinTicks + " ticks");
        }
    }

    private void flag(String details) {
        if (isExempt()) {
            return;
        }
        if (debugging()) {
            debug(details + " buffer=" + buffer());
        }
        if (raiseBuffer(1.0)) {
            violation(details);
        }
    }

    /** Equal-interval detector for one kind of action. */
    private final class Rhythm {
        private final String name;
        private long lastTick = Long.MIN_VALUE;
        private long interval = -1L;
        private int run;

        Rhythm(String name) {
            this.name = name;
        }

        void reset() {
            lastTick = Long.MIN_VALUE;
            interval = -1L;
            run = 0;
        }

        void action(long tick) {
            if (lastTick == Long.MIN_VALUE) {
                lastTick = tick;
                return;
            }
            long gap = tick - lastTick;
            if (gap == 0) {
                return;
            }
            lastTick = tick;
            if (gap < minIntervalTicks || gap != interval) {
                interval = gap;
                run = gap < minIntervalTicks ? 0 : 1;
                return;
            }
            if (++run >= periodicSamples) {
                run = 0;
                flag("periodic " + periodicSamples + " " + name + " intervals in a row of exactly " + gap + " ticks");
            }
        }
    }
}
