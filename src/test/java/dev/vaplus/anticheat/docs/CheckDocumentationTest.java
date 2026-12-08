package dev.vaplus.anticheat.docs;

import dev.vaplus.anticheat.testutil.Configs;
import org.bukkit.configuration.ConfigurationSection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Keeps the user-facing documentation in sync with the bundled config. The check reference, the
 * documentation index, the README, the installation guide and the smoke test all state how many
 * checks exist, every documented id must be a configured check, and the shadow-mode note must match
 * {@code options.log-only}. Without this test the drift is invisible: the pages said 51 checks
 * while the plugin had already grown to 70.
 */
@DisplayName("Check documentation")
class CheckDocumentationTest {

    private static final Path CHECK_REFERENCE = Path.of("docs", "CHECKS.md");
    private static final Path DOCS_INDEX = Path.of("docs", "README.md");
    private static final Path README = Path.of("README.md");
    private static final Path INSTALLATION = Path.of("docs", "INSTALLATION.md");
    private static final Path SMOKE_TEST = Path.of("docs", "SMOKE-TEST.md");

    @Test
    @DisplayName("docs/CHECKS.md lists exactly the checks the bundled config configures")
    void checkReferenceMatchesConfig() throws IOException {
        Set<String> configured = configuredIds();
        Map<String, String> documented = documentedRows(read(CHECK_REFERENCE));
        assertEquals(configured, documented.keySet(), "documented check ids must match config.yml");
    }

    @Test
    @DisplayName("README, documentation index, check reference, installation example and smoke test state the count")
    void countsMatch() throws IOException {
        int count = configuredIds().size();
        assertEquals(count, countIn(read(CHECK_REFERENCE), Pattern.compile("VA\\+ has (\\d+) checks"),
                "docs/CHECKS.md"));
        assertEquals(count, countIn(read(README), Pattern.compile("- \\*\\*(\\d+) checks\\*\\*"), "README.md"));
        assertEquals(count, countIn(read(DOCS_INDEX), Pattern.compile("All (\\d+) checks"), "docs/README.md"));
        assertEquals(count, countIn(read(INSTALLATION), Pattern.compile("Enabled with (\\d+) checks"),
                "docs/INSTALLATION.md"));
        assertEquals(count, countIn(read(SMOKE_TEST), Pattern.compile("Enabled with (\\d+) checks"),
                "docs/SMOKE-TEST.md"));
    }

    @Test
    @DisplayName("docs/CHECKS.md marks exactly the checks that ship with options.log-only: true")
    void shadowModeMatchesConfig() throws IOException {
        Map<String, String> rows = documentedRows(read(CHECK_REFERENCE));
        ConfigurationSection checks = Configs.bundledConfig().getConfigurationSection("checks");
        assertNotNull(checks, "the bundled config.yml must have a checks section");
        int shadow = 0;
        for (String id : checks.getKeys(false)) {
            boolean configured = checks.getBoolean(id + ".options.log-only", false);
            String notes = rows.get(id);
            assertNotNull(notes, "docs/CHECKS.md must document the check '" + id + "'");
            String normalizedNotes = notes.toLowerCase(Locale.ROOT);
            boolean documented = normalizedNotes.contains("log-only") || normalizedNotes.contains("shadow");
            assertEquals(configured, documented, "docs/CHECKS.md must "
                    + (configured ? "" : "not ") + "mark '" + id + "' as log-only (notes: " + notes + ")");
            if (configured) {
                shadow++;
            }
        }
        assertTrue(shadow > 0, "the bundled config must ship at least one shadow-mode check");
    }

    private static Set<String> configuredIds() {
        ConfigurationSection checks = Configs.bundledConfig().getConfigurationSection("checks");
        assertNotNull(checks, "the bundled config.yml must have a checks section");
        return new LinkedHashSet<>(checks.getKeys(false));
    }

    /** Id to notes cell from the check tables: rows of the form {@code | `speed` | Speed | ... |}. */
    private static Map<String, String> documentedRows(String markdown) {
        Matcher matcher = Pattern.compile("^\\| `([a-z0-9-]+)` \\|([^|]*)\\|([^|]*)\\|([^|]*)\\|\\s*$",
                Pattern.MULTILINE).matcher(markdown);
        Map<String, String> rows = new LinkedHashMap<>();
        while (matcher.find()) {
            rows.put(matcher.group(1), matcher.group(4).trim());
        }
        return rows;
    }

    private static int countIn(String text, Pattern pattern, String file) {
        Matcher matcher = pattern.matcher(text);
        assertTrue(matcher.find(), file + " must state the check count (" + pattern.pattern() + ")");
        return Integer.parseInt(matcher.group(1));
    }

    private static String read(Path path) throws IOException {
        assertTrue(Files.isRegularFile(path), "missing " + path.toAbsolutePath());
        return Files.readString(path, StandardCharsets.UTF_8);
    }
}
