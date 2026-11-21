package dev.vaplus.anticheat.dev;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Developer build flag. {@code vaplus-build.properties} is filtered by Maven: the default build
 * writes {@code dev=false}, {@code mvn -Pdev package} writes {@code dev=true}. Developer-only
 * features (test bots) are registered only in a developer build.
 */
public final class DevMode {

    private static final boolean ENABLED = load();

    private DevMode() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    private static boolean load() {
        try (InputStream in = DevMode.class.getClassLoader().getResourceAsStream("vaplus-build.properties")) {
            if (in == null) {
                return false;
            }
            Properties properties = new Properties();
            properties.load(in);
            return Boolean.parseBoolean(properties.getProperty("dev", "false").trim());
        } catch (IOException | IllegalArgumentException failure) {
            return false;
        }
    }
}
