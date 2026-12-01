package com.cretas.aims.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-TEST-CSRF403-1202: the test profile must exclude every auto-configuration a production profile excludes.
 *
 * <p>{@code application-test.properties} sets {@code spring.autoconfigure.exclude} and so replaces the list in
 * {@code application.properties} instead of adding to it. When that line named only Redis, every full context run
 * under {@code -Dspring.profiles.active=test} (the CI setting) loaded Boot's default {@code SecurityFilterChain} and
 * CSRF filter, which production never loads. A write request then got CSRF's empty 403 before the application's own
 * interceptors ran, so a test that asserted only "403" stayed green even if the application check were deleted.
 *
 * <p>Production profiles are read from the source tree, not the classpath, so a same-named file under
 * {@code src/test/resources} cannot stand in for them.
 */
@DisplayName("test profile excludes every auto-configuration production excludes")
class TestProfileAutoconfigureExcludeParityContractTest {

    private static final String KEY = "spring.autoconfigure.exclude";
    private static final Path MAIN = Path.of("src", "main", "resources");
    private static final Path TEST_PROFILE = Path.of("src", "test", "resources", "application-test.properties");
    /** The profiles production starts with (application + pg / pg-prod / prod overlays). */
    private static final List<String> PRODUCTION_FILES = List.of(
            "application.properties", "application-pg.properties",
            "application-pg-prod.properties", "application-prod.properties");
    private static final String SECURITY =
            "org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration";
    private static final String MANAGEMENT_SECURITY =
            "org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration";

    @Test
    @DisplayName("application-test.properties names every production exclude entry")
    void testProfileContainsEveryProductionExclude() throws IOException {
        Set<String> production = new LinkedHashSet<>();
        for (String file : PRODUCTION_FILES) {
            Set<String> entries = excludes(MAIN.resolve(file));
            assertThat(entries).as("INSTRUMENT DEAD: %s has no %s entries", file, KEY).isNotEmpty();
            assertThat(entries).as("%s no longer excludes Spring Security; re-check this contract", file)
                    .contains(SECURITY);
            production.addAll(entries);
        }
        // Positive control: the union this check enforces really contains both security auto-configurations.
        assertThat(production).contains(SECURITY, MANAGEMENT_SECURITY);

        Set<String> test = excludes(TEST_PROFILE);
        assertThat(test)
                .as("application-test.properties replaces the production %s list; it must keep every production entry"
                        + " (missing ones let Boot's default security chain and CSRF into test contexts)", KEY)
                .containsAll(production);
    }

    private static Set<String> excludes(Path file) throws IOException {
        assertThat(file).as("INSTRUMENT DEAD: run from the cretas-api module directory").isRegularFile();
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        String value = properties.getProperty(KEY);
        if (value == null) {
            return Set.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(entry -> !entry.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
