package com.cretas.aims.codequality;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AI-ARCH-CLEAN-1128, origin/main 540f7c6a51: existing rule surfaces may shrink. */
class AiArchitectureRatchetContractTest {
    private static final Path JAVA = Path.of("src/main/java/com/cretas/aims");
    private static final Path ROOT = Path.of("../../..");
    private static final Set<String> PHRASE_TABLES = Set.of("phraseToIntentMapping", "commonPhraseMapping");
    private static final Set<String> PHRASE_CLASSES = Set.of("BusinessQueryPhrases", "NamedReadPhrases");
    private static final Pattern JAVA_PREFILTER = Pattern.compile(
            "match(?:Specific)?Phrase|(?:BusinessQuery|NamedRead)Phrases|IntentHandler|getKeywords|filterRelevantIntents");
    private static final Pattern NON_CODE = Pattern.compile(
            "(?s)/\\*.*?\\*/|//[^\\r\\n]*+|'(?:\\\\.|[^'\\\\]++)*+'"
                    + "|\"(?:\\\\.|[^\"\\\\]++)*+\"|\\x60(?:\\\\.|[^\\x60\\\\]++)*+\\x60");
    private static final Pattern VUE_SCRIPT = Pattern.compile("(?s)<script\\b[^>]*>(.*?)</script\\s*>");
    private static final Map<String, Integer> KEYWORD_READ_LIMITS = Map.ofEntries(
            // Candidate narrowing and LLM input.
            Map.entry("ConversationServiceImpl.java", 2),
            Map.entry("FactoryAssemblyConversationServiceImpl.java", 2),
            Map.entry("LlmIntentFallbackClientImpl.java", 10),
            // Diagnostics, configuration, learning or calibration.
            Map.entry("IntentAnalysisController.java", 1),
            Map.entry("TestIntentMatchingTool.java", 1),
            Map.entry("UpdateIntentTool.java", 1),
            Map.entry("IntentConfigWriteGuard.java", 1),
            Map.entry("IntentConfigRollbackService.java", 3),
            Map.entry("KeywordLearningServiceImpl.java", 2),
            Map.entry("ConfidenceCalibrationServiceImpl.java", 2),
            // Separate catalogs: RAG query types and tool descriptors.
            Map.entry("AgenticRAGRouterServiceImpl.java", 1),
            Map.entry("ToolRouterServiceImpl.java", 4)
    );
    private static Counts javaCounts;

    @BeforeAll
    static void readJavaSourceCounts() throws IOException {
        javaCounts = readJava();
    }

    @Test
    void javaPhraseRulesAndHandlerImplementationsCanOnlyDecrease() {
        assertAll(
                () -> cap("Java matchPhrase calls and method references", javaCounts.get("matchPhrase"), 10),
                () -> cap("Java alternative phrase matcher calls", javaCounts.get("alternativePhrase"), 0),
                () -> cap("Java phrase candidate calls", javaCounts.get("phraseCandidate"), 4),
                () -> cap("IntentKnowledgeBase phrase table writes", javaCounts.get("phrasePut"), 5089),
                () -> cap("IntentKnowledgeBase bulk phrase table writes", javaCounts.get("phraseBulk"), 0),
                () -> cap("IntentKnowledgeBase growth phrase list entries", javaCounts.get("growthEntries"), 12),
                () -> cap("BusinessQueryPhrases Pattern fields", javaCounts.get("BusinessQueryPhrases"), 11),
                () -> cap("NamedReadPhrases Pattern fields", javaCounts.get("NamedReadPhrases"), 12),
                () -> cap("IntentHandler implementations and extensions", javaCounts.get("IntentHandler"), 0)
        );
    }

    @Test
    void keywordCatalogReadersAndCandidateRoutesCanOnlyDecrease() throws IOException {
        // Unknown consumers have a zero budget. The existing readers include
        // prompt/candidate inputs and diagnostics so their presence grants no new
        // path in AIIntentServiceImpl or IntentRecognitionPipelineServiceImpl.
        assertAll(javaCounts.keywordReads.entrySet().stream().map(entry -> () ->
                cap("Java catalog keyword getter in " + entry.getKey(), entry.getValue(),
                        KEYWORD_READ_LIMITS.getOrDefault(entry.getKey(), 0))));
        cap("Java conversation keyword candidate filters", javaCounts.get("filterRelevantIntents"), 2);

        Path ai = ROOT.resolve("backend/python/ai");
        Pattern pythonRead = Pattern.compile(
                "\\.get\\(\\s*['\"]keywords['\"]|\\[\\s*['\"]keywords['\"]\\s*\\]|\\.keywords\\b");
        try (var files = Files.walk(ai)) {
            var paths = files.filter(Files::isRegularFile).filter(path -> path.toString().endsWith(".py")).toList();
            assertFalse(paths.isEmpty(), "Python AI sources are required");
            for (Path path : paths) {
                String name = ai.relativize(path).toString().replace('\\', '/');
                // Domain metadata is separate from ai_intent_configs. DB hydration
                // and the learner each have one read, and decision.py has one prompt read.
                int limit = switch (name) {
                    case "db.py", "learning/keyword_learner.py", "matcher/decision.py" -> 1;
                    case "intent_domain.py" -> 2;
                    default -> 0;
                };
                long actual = pythonRead.matcher(Files.readString(path)).results().count();
                if (actual != 0 || limit != 0) {
                    cap("Python catalog keyword read in " + name, actual, limit);
                }
            }
        }
    }

    @Test
    void frontendTextRoutingCanOnlyDecrease() throws IOException {
        Path rn = ROOT.resolve("frontend/CretasFoodTrace/src");
        Path web = ROOT.resolve("web-admin/src");
        cap("RN detectAnalysisMode calls", frontendCalls(rn, Pattern.compile(
                "(?<!function )\\bdetectAnalysisMode\\s*(?:\\?\\.)?\\s*\\(")), 14);
        assertAll(
                () -> cap("Web local glossary exits", frontendCalls(web, Pattern.compile(
                        "(?<!function )\\btryLocalMetaAnswer\\s*\\(")), 1),
                () -> cap("Web workdesk economics branches", frontendCalls(web, Pattern.compile(
                        "(?<!function )\\blooksLikeRestaurantEconomicsQuery\\s*\\(")), 2),
                () -> cap("Web direct regex tests on a free-text query", frontendCalls(web, Pattern.compile(
                        "\\.test\\s*\\(\\s*(?:query|userInput\\.value)\\s*\\)")), 1),
                () -> assertFalse(Files.exists(web.resolve(
                        "views/system/product-processes/workflow/workflowAiIntent.ts")),
                        "The workflow's text-based router has a zero budget")
        );
    }

    private static Counts readJava() throws IOException {
        var counts = new Counts();
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "The source ratchet requires a JDK");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = Files.walk(JAVA);
             var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var candidates = new ArrayList<Path>();
            for (Path path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                if (JAVA_PREFILTER.matcher(Files.readString(path)).find()) {
                    candidates.add(path);
                }
            }
            assertFalse(candidates.isEmpty(), "Java AI sources are required");
            var task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"), null,
                    manager.getJavaFileObjectsFromPaths(candidates));
            for (var unit : task.parse()) {
                String file = Path.of(unit.getSourceFile().toUri()).getFileName().toString();
                new JavaRules(counts, file).scan(unit, null);
            }
            var errors = diagnostics.getDiagnostics().stream()
                    .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR).toList();
            assertTrue(errors.isEmpty(), () -> "Could not parse Java AI sources: " + errors);
        }
        return counts;
    }

    private static final class JavaRules extends TreeScanner<Void, Void> {
        private final Counts counts;
        private final String file;

        JavaRules(Counts counts, String file) {
            this.counts = counts;
            this.file = file;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
            if (tree.getMethodSelect() instanceof MemberSelectTree select) {
                recordCall(select.getIdentifier().toString(), select.getExpression().toString());
            } else {
                recordCall(tree.getMethodSelect().toString(), "");
            }
            return super.visitMethodInvocation(tree, unused);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
            recordCall(tree.getName().toString(), tree.getQualifierExpression().toString());
            return super.visitMemberReference(tree, unused);
        }

        @Override
        public Void visitClass(ClassTree tree, Void unused) {
            tree.getImplementsClause().stream().map(Object::toString)
                    .filter(type -> simpleName(type.split("<", 2)[0]).equals("IntentHandler"))
                    .forEach(type -> counts.add("IntentHandler"));
            return super.visitClass(tree, unused);
        }

        @Override
        public Void visitVariable(VariableTree tree, Void unused) {
            String owner = file.replace(".java", "");
            if (PHRASE_CLASSES.contains(owner) && tree.getType() != null
                    && tree.getModifiers().getFlags().contains(Modifier.STATIC)
                    && simpleName(tree.getType().toString()).equals("Pattern")) {
                counts.add(owner);
            }
            if (file.equals("IntentKnowledgeBase.java") && tree.getName().contentEquals("GROWTH_BREAKDOWN_PHRASES")
                    && tree.getInitializer() instanceof MethodInvocationTree list) {
                counts.totals.put("growthEntries", list.getArguments().size());
            }
            return super.visitVariable(tree, unused);
        }

        private void recordCall(String method, String receiver) {
            if (method.equals("matchPhrase") || method.equals("filterRelevantIntents")) {
                counts.add(method);
            }
            if (Set.of("matchSpecificPhrase", "matchPhraseHit").contains(method)
                    && !file.equals("IntentKnowledgeBase.java")) {
                counts.add("alternativePhrase");
            }
            if (PHRASE_CLASSES.contains(simpleName(receiver))
                    && Set.of("intentCode", "costProductName", "archiveTarget").contains(method)
                    && !Set.of("NamedReadQuery.java", "ReportCostQueryTool.java").contains(file)) {
                counts.add("phraseCandidate");
            }
            if (file.equals("IntentKnowledgeBase.java") && PHRASE_TABLES.contains(simpleName(receiver))) {
                switch (method) {
                    case "put", "putIfAbsent" -> counts.add("phrasePut");
                    case "putAll", "compute", "computeIfAbsent", "merge" -> counts.add("phraseBulk");
                    default -> { }
                }
            }
            if (method.equals("getKeywords")) {
                counts.keywordReads.merge(file, 1, Integer::sum);
            }
        }
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static long frontendCalls(Path root, Pattern pattern) throws IOException {
        try (var files = Files.walk(root)) {
            var sources = files.filter(Files::isRegularFile).filter(path -> {
                String name = path.getFileName().toString();
                return name.matches(".*\\.(ts|tsx|js|jsx|vue)") && !name.matches(".*\\.(test|spec|d)\\.[jt]sx?")
                        && !path.toString().contains("__tests__");
            }).toList();
            assertFalse(sources.isEmpty(), () -> "No frontend sources under " + root);
            long total = 0;
            for (Path file : sources) {
                String source = Files.readString(file);
                if (file.toString().endsWith(".vue")) {
                    var script = VUE_SCRIPT.matcher(source);
                    source = script.results().map(match -> match.group(1))
                            .collect(java.util.stream.Collectors.joining("\n"));
                }
                total += pattern.matcher(NON_CODE.matcher(source).replaceAll(" ")).results().count();
            }
            return total;
        }
    }

    private static void cap(String label, long actual, int limit) {
        System.out.printf("AI_ARCH_RATCHET %s: actual=%d limit=%d%n", label, actual, limit);
        assertTrue(actual <= limit, () -> "%s grew: %d > %d".formatted(label, actual, limit));
    }

    private static final class Counts {
        private final Map<String, Integer> totals = new HashMap<>();
        private final Map<String, Integer> keywordReads = new HashMap<>();

        void add(String name) {
            totals.merge(name, 1, Integer::sum);
        }

        int get(String name) {
            return totals.getOrDefault(name, 0);
        }
    }
}
