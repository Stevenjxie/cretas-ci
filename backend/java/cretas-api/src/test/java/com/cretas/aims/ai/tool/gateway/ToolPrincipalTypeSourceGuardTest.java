package com.cretas.aims.ai.tool.gateway;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B397 source gate: every gateway principal is built with an explicit type that comes from the
 * authenticated context, never assumed or inferred from the numeric id.
 *
 * <p>Scans {@code src/main/java} (comments and string literals blanked) for every
 * {@code new ExecutionPrincipal(...)} and every {@code <AuthenticatedToolPrincipalFactory>.create(...)}
 * call, parses the argument list and checks the type argument against a closed list of sources:</p>
 * <ul>
 *   <li>interactive entries: {@code PrincipalType.fromActor(actor.type())} or
 *       {@code AuthenticatedToolPrincipalFactory.interactiveType(...)} (JWT / trusted async actor);</li>
 *   <li>the autonomous runner: {@code PrincipalType.SYSTEM_RUN_AS} (verified run-as) and
 *       {@code PrincipalType.SYSTEM} (scheduler attribution of a refusal);</li>
 *   <li>the factory and policy themselves: their typed parameter / the re-read type.</li>
 * </ul>
 * A hard-coded {@code PrincipalType.FACTORY_USER} at an entry is an assumption, not a typed identity,
 * and fails the gate. Every call site is counted per file, so a new site must be registered here.
 */
class ToolPrincipalTypeSourceGuardTest {

    private static final Path MAIN = Paths.get("src", "main", "java");

    private static final Pattern INTERACTIVE = Pattern.compile(
            "^(PrincipalType\\.fromActor\\([a-zA-Z_$][\\w$]*\\.type\\(\\)\\)"
                    + "|(com\\.cretas\\.aims\\.ai\\.tool\\.gateway\\.)?AuthenticatedToolPrincipalFactory"
                    + "\\.interactiveType\\(.+\\))$", Pattern.DOTALL);

    /** file -> allowed type expressions beyond {@link #INTERACTIVE}. */
    private static final Map<String, Set<String>> EXTRA_ALLOWED = Map.of(
            "AutonomousToolRunner.java", Set.of("PrincipalType.SYSTEM_RUN_AS", "PrincipalType.SYSTEM"),
            "AuthenticatedToolPrincipalFactory.java", Set.of("principalType"),
            "ToolPrincipalPolicy.java", Set.of("asserted.principalType()", "PrincipalType.PLATFORM_USER"),
            "CanvasAIController.java", Set.of("principalType"));

    /** Typed identity sites per file (constructor + factory calls). */
    private static final Map<String, Integer> EXPECTED_SITES = Map.ofEntries(
            Map.entry("AuthenticatedToolPrincipalFactory.java", 1),
            Map.entry("ToolPrincipalPolicy.java", 2),
            Map.entry("CanvasAIController.java", 1),
            Map.entry("AutonomousToolRunner.java", 3),
            Map.entry("InventoryAnalysisWorkflow.java", 1),
            Map.entry("AiProductCreateController.java", 1),
            Map.entry("FactoryChartAnalysisController.java", 1),
            Map.entry("FactoryConfigAuthorization.java", 1),
            Map.entry("FactoryLanguageConfigService.java", 1),
            Map.entry("ToolDispatchService.java", 1),
            Map.entry("ControlledPurchaseTaskExecutionService.java", 1),
            Map.entry("SkillExecutorImpl.java", 2));

    /** Only these files may still name the legacy persisted value. */
    private static final Map<String, Integer> LEGACY_USER_REFERENCES = Map.of(
            "ExecutionPrincipal.java", 1,
            "ToolExecutionLedgerService.java", 1,
            "AutonomousGrantService.java", 1);

    private static final Pattern FACTORY_HOLDER = Pattern.compile(
            "AuthenticatedToolPrincipalFactory\\s+(\\w+)\\s*[;=,)]");
    private static final Pattern NEW_PRINCIPAL = Pattern.compile(
            "new\\s+(com\\.cretas\\.aims\\.ai\\.tool\\.gateway\\.)?ExecutionPrincipal\\s*\\(");
    private static final Pattern LEGACY_USER = Pattern.compile("PrincipalType\\s*\\.\\s*USER\\b");

    @Test
    void everyGatewayPrincipalCarriesATypeFromTheAuthenticatedContext() throws IOException {
        Map<String, Integer> sites = new TreeMap<>();
        Map<String, Integer> legacy = new TreeMap<>();
        List<String> violations = new ArrayList<>();
        List<String> table = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                String name = file.getFileName().toString();
                String code = blankCommentsAndStrings(Files.readString(file, StandardCharsets.UTF_8));
                if (!name.equals("PrincipalType.java")) {
                    Matcher legacyUse = LEGACY_USER.matcher(code);
                    while (legacyUse.find()) {
                        legacy.merge(name, 1, Integer::sum);
                    }
                }
                Matcher ctor = NEW_PRINCIPAL.matcher(code);
                while (ctor.find()) {
                    List<String> args = arguments(code, ctor.end());
                    String type = args.size() == 7 ? args.get(3) : "<" + args.size() + " args>";
                    check(name, "new ExecutionPrincipal", type, code, sites, violations, table);
                }
                Set<String> holders = new LinkedHashSet<>();
                Matcher holder = FACTORY_HOLDER.matcher(code);
                while (holder.find()) {
                    holders.add(holder.group(1));
                }
                for (String receiver : holders) {
                    Matcher call = Pattern.compile("\\b" + Pattern.quote(receiver) + "\\s*\\.\\s*create\\s*\\(")
                            .matcher(code);
                    while (call.find()) {
                        List<String> args = arguments(code, call.end());
                        String type = args.size() == 4 ? args.get(0) : "<" + args.size() + " args>";
                        check(name, receiver + ".create", type, code, sites, violations, table);
                    }
                }
            }
        }
        System.out.println("B397 typed principal sites (" + table.size() + "):\n  " + String.join("\n  ", table));

        assertThat(violations).as("untyped or assumed gateway principals").isEmpty();
        assertThat(sites).as("typed principal sites per file (register new sites here)")
                .isEqualTo(new TreeMap<>(EXPECTED_SITES));
        assertThat(legacy).as("legacy PrincipalType.USER references outside the enum")
                .isEqualTo(new TreeMap<>(LEGACY_USER_REFERENCES));
    }

    @Test
    void factoryOffersNoUntypedConstruction() {
        List<Method> creates = Arrays.stream(AuthenticatedToolPrincipalFactory.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("create"))
                .toList();
        assertThat(creates).isNotEmpty();
        assertThat(creates).allSatisfy(method -> assertThat(method.getParameterTypes()[0])
                .as(method.toString()).isEqualTo(PrincipalType.class));
    }

    @Test
    void interactiveTypeRequiresAnAuthenticatedActorEvenWithoutAnHttpRequest() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> AuthenticatedToolPrincipalFactory.interactiveType(42L))
                .isInstanceOf(SecurityException.class);
        var actor = new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 42L, "FACTORY-A", "viewer");
        try (var scope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(AuthenticatedToolPrincipalFactory.interactiveType(42L)).isEqualTo(PrincipalType.FACTORY_USER);
        }
    }

    private static void check(String file, String site, String type, String code,
            Map<String, Integer> sites, List<String> violations, List<String> table) {
        String normalized = type.replaceAll("\\s+", "");
        boolean allowed = INTERACTIVE.matcher(normalized).matches()
                || EXTRA_ALLOWED.getOrDefault(file, Set.of()).contains(normalized);
        if (allowed && file.equals("CanvasAIController.java") && normalized.equals("principalType")) {
            allowed = Pattern.compile("principalType\\s*=\\s*[\\w.\\s]*AuthenticatedToolPrincipalFactory"
                    + "\\s*\\.\\s*interactiveType\\s*\\(").matcher(code).find();
        }
        sites.merge(file, 1, Integer::sum);
        table.add(file + " | " + site + " | " + normalized + (allowed ? "" : "  <-- VIOLATION"));
        if (!allowed) {
            violations.add(file + ": " + site + " type=" + normalized);
        }
    }

    /** Top-level arguments of the call whose '(' ends right before {@code start}. */
    static List<String> arguments(String code, int start) {
        List<String> args = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = start; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(' || c == '[' || c == '{' || c == '<' && isGenericOpen(code, i)) {
                depth++;
            } else if (c == ')' || c == ']' || c == '}' || c == '>' && depth > 0 && isGenericClose(code, i)) {
                if (depth == 0 && c == ')') {
                    if (!current.toString().isBlank()) {
                        args.add(current.toString().trim());
                    }
                    return args;
                }
                depth--;
            } else if (c == ',' && depth == 0) {
                args.add(current.toString().trim());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        throw new IllegalStateException("unterminated call at " + start);
    }

    private static boolean isGenericOpen(String code, int i) {
        return i > 0 && Character.isJavaIdentifierPart(code.charAt(i - 1))
                && i + 1 < code.length() && Character.isUpperCase(code.charAt(i + 1));
    }

    private static boolean isGenericClose(String code, int i) {
        return i > 0 && (Character.isJavaIdentifierPart(code.charAt(i - 1)) || code.charAt(i - 1) == '>');
    }

    /** Replaces comments and string/char literal contents with spaces, keeping offsets. */
    static String blankCommentsAndStrings(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        while (i < source.length()) {
            char c = source.charAt(i);
            if (source.startsWith("\"\"\"", i)) {
                int end = source.indexOf("\"\"\"", i + 3);
                end = end < 0 ? source.length() : end + 3;
                out.append("\"\"").append(" ".repeat(Math.max(0, end - i - 2)));
                i = end;
            } else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < source.length() && source.charAt(j) != c) {
                    j += source.charAt(j) == '\\' ? 2 : 1;
                }
                j = Math.min(j + 1, source.length());
                out.append(c).append(" ".repeat(Math.max(0, j - i - 2))).append(c);
                i = j;
            } else if (source.startsWith("//", i)) {
                int end = source.indexOf('\n', i);
                end = end < 0 ? source.length() : end;
                out.append(" ".repeat(end - i));
                i = end;
            } else if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                end = end < 0 ? source.length() : end + 2;
                for (int k = i; k < end; k++) {
                    out.append(source.charAt(k) == '\n' ? '\n' : ' ');
                }
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
