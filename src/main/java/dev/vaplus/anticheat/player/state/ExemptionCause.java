package dev.vaplus.anticheat.player.state;

/**
 * Situations in which some checks must not judge the player. Trackers grant them; checks decide
 * which ones are relevant via {@link ExemptionState#anyActive(long)} with a precomputed mask.
 *
 * <p>Granted today: JOIN, RESPAWN, GAMEMODE_CHANGE, ABILITY_CHANGE ({@code GameStateTracker}),
 * WORLD_CHANGE (respawn into another world, {@code GameStateTracker}), VEHICLE
 * ({@code PassengerTracker}), RIPTIDE (server spin flag, {@code PoseFlagsTracker}).
 *
 * <p>Deliberately never granted, because a timed blanket exemption would open a bypass (e.g. every hit
 * in PvP would switch off movement checks) and the case is already handled precisely elsewhere:
 * KNOCKBACK / EXPLOSION (modelled by {@code VelocityState} / the engine), TELEPORT (teleport gate in
 * {@code MovementProcessor}), ATTRIBUTE_CHANGE (pending-attribute state), ELYTRA_BOOST (server rocket
 * tracking in {@code ElytraCheck}). Not granted yet for lack of a forgery-proof source: WIND_CHARGE,
 * BOUNCE, LUNGE, PORTAL. Checks keep listing them so a future tracker only has to grant them.
 */
public enum ExemptionCause {
    JOIN,
    RESPAWN,
    WORLD_CHANGE,
    TELEPORT,
    GAMEMODE_CHANGE,
    ABILITY_CHANGE,
    ATTRIBUTE_CHANGE,
    VEHICLE,
    KNOCKBACK,
    EXPLOSION,
    PORTAL,
    ELYTRA_BOOST,
    WIND_CHARGE,
    RIPTIDE,
    BOUNCE,
    LUNGE;

    private final long bit = 1L << ordinal();

    public long bit() {
        return bit;
    }

    /** Builds a mask; call once into a {@code static final} field, never on the hot path. */
    public static long mask(ExemptionCause... causes) {
        long mask = 0L;
        for (ExemptionCause cause : causes) {
            mask |= cause.bit;
        }
        return mask;
    }
}
