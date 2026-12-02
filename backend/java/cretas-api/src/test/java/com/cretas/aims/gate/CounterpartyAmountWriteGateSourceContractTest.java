package com.cretas.aims.gate;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-CREDIT-WRITE-AMOUNT-1202 (B577) source gate: every place a person can set a counterparty's credit limit /
 * current balance / credit status goes through {@code CounterpartyAmountWriteGate.require} first.
 *
 * <ol>
 *   <li>Closure: across {@code src/main/java}, the setters {@code setCreditLimit} / {@code setCreditStatus} /
 *       {@code setCurrentBalance} and the customer / supplier mapper {@code toEntity} / {@code updateEntity} are
 *       called only from the gated services and the mappers, plus {@code setCurrentBalance} from the ledger
 *       posting services (organizer 口径 8: postings are a business process, not a person writing the field).</li>
 *   <li>Order: inside the gated services, every method that writes (directly, through a mapper, or through a
 *       private converter that writes) calls the gate (directly or through a same-class helper that calls it)
 *       before its first write.</li>
 *   <li>Count (hard constraint 8): the set of service methods carrying the gate is exactly the registered entry
 *       list, so deleting the gate from an entry that writes only through another method (JSON import) is red.</li>
 * </ol>
 *
 * <p>Comments and string literals are blanked before matching, so a commented-out gate call does not count.</p>
 */
class CounterpartyAmountWriteGateSourceContractTest {
    private static final Path MAIN = Path.of("src/main/java");
    private static final String GATE = "CounterpartyAmountWriteGate.require(";
    private static final Pattern SETTER = Pattern.compile("\\.(setCreditLimit|setCreditStatus|setCurrentBalance)\\s*\\(");
    private static final Pattern MAPPER_WRITE =
            Pattern.compile("\\b(customerMapper|supplierMapper)\\s*\\.\\s*(toEntity|updateEntity)\\s*\\(");
    private static final Pattern METHOD = Pattern.compile(
            "(?:public|protected|private)\\s+(?:static\\s+)?(?:final\\s+)?[\\w<>\\[\\], .?]+?\\s+(\\w+)\\s*\\(([^;{)]*)\\)\\s*(?:throws[^{;]+)?\\{");

    private static final String CUSTOMER_SERVICE = "com/cretas/aims/service/impl/CustomerServiceImpl.java";
    private static final String SUPPLIER_SERVICE = "com/cretas/aims/service/impl/SupplierServiceImpl.java";
    private static final Set<String> GATED_SERVICES = Set.of(CUSTOMER_SERVICE, SUPPLIER_SERVICE);
    private static final Set<String> MAPPERS = Set.of(
            "com/cretas/aims/mapper/CustomerMapper.java", "com/cretas/aims/mapper/SupplierMapper.java");
    /** Ledger postings that move balances as part of a business document (口径 8). Balance setter only. */
    private static final Set<String> POSTINGS = Set.of(
            "com/cretas/aims/service/finance/impl/ArApServiceImpl.java",
            "com/cretas/aims/service/finance/impl/PayableSettlementServiceImpl.java",
            "com/cretas/aims/service/inventory/impl/PaymentRequestServiceImpl.java",
            "com/cretas/aims/service/inventory/ReturnRefundService.java");

    /** Entry list of SEC-CREDIT-WRITE-AMOUNT-1202; the receipt's 入口全表 rows marked 加门. */
    private static final Map<String, Set<String>> GATED_ENTRIES = Map.of(
            CUSTOMER_SERVICE, Set.of("createCustomer", "updateCustomer", "updateCreditLimit", "updateCurrentBalance",
                    "importCustomersFromExcel", "importCustomers"),
            SUPPLIER_SERVICE, Set.of("createSupplier", "updateSupplier", "updateCreditLimit",
                    "importSuppliersFromExcel", "importSuppliers"));

    @Test
    void amountSettersAndCounterpartyMapperWritesAreConfinedToGatedServicesMappersAndPostings() throws IOException {
        List<String> violations = new ArrayList<>();
        int seen = 0;
        for (Path file : javaFiles()) {
            String rel = MAIN.relativize(file).toString().replace('\\', '/');
            String code = blank(Files.readString(file, StandardCharsets.UTF_8));
            Matcher setter = SETTER.matcher(code);
            while (setter.find()) {
                seen++;
                boolean allowed = GATED_SERVICES.contains(rel) || MAPPERS.contains(rel)
                        || ("setCurrentBalance".equals(setter.group(1)) && POSTINGS.contains(rel));
                if (!allowed) violations.add(rel + ":" + line(code, setter.start()) + " " + setter.group(1));
            }
            Matcher mapper = MAPPER_WRITE.matcher(code);
            while (mapper.find()) {
                seen++;
                if (!GATED_SERVICES.contains(rel)) {
                    violations.add(rel + ":" + line(code, mapper.start()) + " " + mapper.group());
                }
            }
        }
        // positive reading: the scan really sees the known writers (mappers, services, postings)
        assertThat(seen).as("writes found by the scan").isGreaterThanOrEqualTo(20);
        assertThat(violations).as("credit limit / balance / credit status written outside the gate's reach "
                + "(route it through CounterpartyAmountWriteGate in a gated service, or register a posting)").isEmpty();
    }

    @Test
    void everyWritingServiceMethodCallsTheGateBeforeItsFirstWriteAndTheEntryListIsExact() throws IOException {
        List<String> violations = new ArrayList<>();
        for (String rel : new TreeSet<>(GATED_SERVICES)) {
            Map<String, String> methods = methods(blank(Files.readString(MAIN.resolve(rel), StandardCharsets.UTF_8)));
            Set<String> helpers = new TreeSet<>();
            for (var m : methods.entrySet()) {
                if (m.getValue().contains(GATE)) helpers.add(m.getKey());
            }
            // a converter writes without any gate and is only reached from other methods of the class
            Set<String> converters = new TreeSet<>();
            for (var m : methods.entrySet()) {
                boolean called = methods.entrySet().stream().anyMatch(e -> !e.getKey().equals(m.getKey())
                        && Pattern.compile("\\b" + m.getKey() + "\\s*\\(").matcher(e.getValue()).find());
                if (called && firstCall(m.getValue(), helpers, m.getKey()) < 0
                        && firstWrite(m.getValue(), Set.of()) >= 0) {
                    converters.add(m.getKey());
                }
            }
            Set<String> gated = new TreeSet<>();
            for (var m : methods.entrySet()) {
                String body = m.getValue();
                int gate = firstCall(body, helpers, m.getKey());
                if (gate >= 0) gated.add(m.getKey());
                if (converters.contains(m.getKey())) continue;
                int write = firstWrite(body, converters);
                if (write >= 0 && (gate < 0 || gate > write)) {
                    violations.add(rel + "#" + m.getKey() + " writes an amount field before/without "
                            + "CounterpartyAmountWriteGate.require");
                }
            }
            gated.removeIf(name -> helpers.contains(name) && !GATED_ENTRIES.get(rel).contains(name)
                    && name.startsWith("require"));
            assertThat(gated).as(rel + ": methods carrying the gate == registered entries").isEqualTo(
                    new TreeSet<>(GATED_ENTRIES.get(rel)));
            for (String converter : converters) {
                List<String> callers = methods.entrySet().stream()
                        .filter(e -> !e.getKey().equals(converter))
                        .filter(e -> Pattern.compile("\\b" + converter + "\\s*\\(").matcher(e.getValue()).find())
                        .map(Map.Entry::getKey).toList();
                assertThat(callers).as(rel + ": callers of writing converter " + converter + " are gated entries")
                        .isNotEmpty().allSatisfy(caller -> assertThat(gated).contains(caller));
            }
        }
        assertThat(violations).isEmpty();
    }

    // ------------------------------------------------------------------ scanning helpers

    private static int firstWrite(String body, Set<String> converters) {
        int first = -1;
        for (Pattern p : List.of(SETTER, MAPPER_WRITE)) {
            Matcher m = p.matcher(body);
            if (m.find() && (first < 0 || m.start() < first)) first = m.start();
        }
        for (String converter : converters) {
            Matcher m = Pattern.compile("\\b" + converter + "\\s*\\(").matcher(body);
            if (m.find() && (first < 0 || m.start() < first)) first = m.start();
        }
        return first;
    }

    /** Position of the first gate call or same-class gate-helper call (not counting a helper's own body). */
    private static int firstCall(String body, Set<String> helpers, String self) {
        int first = body.indexOf(GATE);
        for (String helper : helpers) {
            if (helper.equals(self)) continue;
            Matcher m = Pattern.compile("\\b" + helper + "\\s*\\(").matcher(body);
            if (m.find() && (first < 0 || m.start() < first)) first = m.start();
        }
        return first;
    }

    /** method name -> body (overloads concatenated); bodies located by brace matching on blanked code. */
    private static Map<String, String> methods(String code) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = METHOD.matcher(code);
        int from = 0;
        while (m.find(from)) {
            int open = m.end() - 1;
            int depth = 0;
            int end = open;
            for (int i = open; i < code.length(); i++) {
                char c = code.charAt(i);
                if (c == '{') depth++;
                else if (c == '}' && --depth == 0) { end = i; break; }
            }
            out.merge(m.group(1), code.substring(open, end + 1), (a, b) -> a + "\n" + b);
            from = end + 1;
        }
        return out;
    }

    private static List<Path> javaFiles() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static int line(String code, int index) {
        int line = 1;
        for (int i = 0; i < index; i++) if (code.charAt(i) == '\n') line++;
        return line;
    }

    /** Blank comments, string / char / text-block literals with spaces, keeping offsets and newlines. */
    static String blank(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        while (i < src.length()) {
            char c = src.charAt(i);
            if (src.startsWith("//", i)) {
                while (i < src.length() && src.charAt(i) != '\n') { out.append(' '); i++; }
            } else if (src.startsWith("/*", i)) {
                int end = src.indexOf("*/", i + 2);
                end = end < 0 ? src.length() : end + 2;
                for (; i < end; i++) out.append(src.charAt(i) == '\n' ? '\n' : ' ');
            } else if (src.startsWith("\"\"\"", i)) {
                int end = src.indexOf("\"\"\"", i + 3);
                end = end < 0 ? src.length() : end + 3;
                for (; i < end; i++) out.append(src.charAt(i) == '\n' ? '\n' : ' ');
            } else if (c == '"' || c == '\'') {
                out.append(' ');
                i++;
                while (i < src.length() && src.charAt(i) != c) {
                    if (src.charAt(i) == '\\') { out.append(' '); i++; }
                    if (i < src.length()) { out.append(src.charAt(i) == '\n' ? '\n' : ' '); i++; }
                }
                if (i < src.length()) { out.append(' '); i++; }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    @Test
    void blankingRemovesCommentedOutGateCalls() {
        String code = "void a() { // CounterpartyAmountWriteGate.require(x)\n x.setCreditLimit(1); }";
        assertThat(blank(code)).doesNotContain(GATE).contains(".setCreditLimit(");
        assertThat(new TreeMap<>(methods("public void a() { if (x) { y(); } }\n private int b(int z) { return z; }")))
                .containsOnlyKeys("a", "b");
    }
}
