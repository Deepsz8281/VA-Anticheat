package dev.vaplus.anticheat.check.impl.combat;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** Immutable similarity profiles exported by scripts/train_killaura.py. */
final class KillauraModel {

    static final int VERSION = 2;
    private static final String RESOURCE = "/models/killaura-v" + VERSION + ".properties";
    private static final String FEATURES = "yaw_miss,attack_speed,cadence_stability";
    private static final int MAX_PROFILES = 8;

    private record Profile(double yawMiss, double attackSpeed, double cadenceStability) {
    }

    private final Profile[] profiles;
    private final double threshold;

    private KillauraModel(Profile[] profiles, double threshold) {
        this.profiles = profiles;
        this.threshold = threshold;
    }

    private static final class Bundled {
        private static final KillauraModel MODEL = loadBundled();
    }

    static KillauraModel bundled() {
        return Bundled.MODEL;
    }

    private static KillauraModel loadBundled() {
        try (InputStream stream = KillauraModel.class.getResourceAsStream(RESOURCE)) {
            return load(stream);
        } catch (IOException error) {
            System.getLogger(KillauraModel.class.getName()).log(System.Logger.Level.WARNING,
                    "Cannot load " + RESOURCE + "; killaura-model will not score attacks", error);
            return null;
        }
    }

    static KillauraModel load(InputStream stream) throws IOException {
        if (stream == null) {
            throw new IOException("Missing KillAura model");
        }
        Properties values = new Properties();
        try {
            values.load(stream);
            if (!Integer.toString(VERSION).equals(values.getProperty("version"))
                    || !FEATURES.equals(values.getProperty("features"))) {
                throw new IOException("Incompatible KillAura model schema or feature order");
            }
            String[] entries = values.getProperty("profiles", "").split(";", MAX_PROFILES + 1);
            double threshold = normalized(values.getProperty("threshold", ""));
            if (entries.length > MAX_PROFILES || threshold <= 0.0 || threshold >= 1.0) {
                throw new IOException("Invalid KillAura model profile count or threshold");
            }
            Profile[] profiles = new Profile[entries.length];
            for (int i = 0; i < entries.length; i++) {
                String[] coordinates = entries[i].split(",", 4);
                if (coordinates.length != 3) {
                    throw new IOException("Invalid KillAura model profile");
                }
                profiles[i] = new Profile(normalized(coordinates[0]), normalized(coordinates[1]),
                        normalized(coordinates[2]));
            }
            return new KillauraModel(profiles, threshold);
        } catch (IllegalArgumentException error) {
            throw new IOException("Malformed KillAura model", error);
        }
    }

    private static double normalized(String text) {
        double value = Double.parseDouble(text);
        if (!(value >= 0.0 && value <= 1.0)) {
            throw new NumberFormatException("Model value outside [0, 1]");
        }
        return value;
    }

    double threshold() {
        return threshold;
    }

    static double yawMiss(double yaw, double targetYaw, double allowance) {
        double error = Math.abs(Math.IEEEremainder(yaw - targetYaw, 360.0));
        return Math.clamp((error - allowance) / 10.0, 0.0, 1.0);
    }

    static double attackSpeed(double meanGapMillis) {
        return Math.clamp((900.0 - meanGapMillis) / 750.0, 0.0, 1.0);
    }

    static double cadenceStability(double meanGapMillis, double meanSquaredGapMillis) {
        double variance = Math.max(0.0, meanSquaredGapMillis - meanGapMillis * meanGapMillis);
        return Math.max(0.0, 1.0 - 2.0 * Math.sqrt(variance) / meanGapMillis);
    }

    /** One minus distance to the nearest profile, clipped at zero. Not a probability of cheating. */
    double similarity(double yawMiss, double attackSpeed, double cadenceStability) {
        double nearestSquared = 1.0; // Distances of 1 or more have zero similarity.
        for (Profile profile : profiles) {
            double yaw = yawMiss - profile.yawMiss();
            double speed = attackSpeed - profile.attackSpeed();
            double cadence = cadenceStability - profile.cadenceStability();
            double distance = yaw * yaw + speed * speed + cadence * cadence;
            if (distance < nearestSquared) {
                nearestSquared = distance;
            }
        }
        return 1.0 - Math.sqrt(nearestSquared);
    }
}
