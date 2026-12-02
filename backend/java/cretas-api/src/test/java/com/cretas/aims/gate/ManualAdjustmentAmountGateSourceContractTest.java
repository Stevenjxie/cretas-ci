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
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-ADJUST-AMOUNT-1202: new rules of the counterparty amount write gate (same gate as
 * {@link CounterpartyAmountWriteGateSourceContractTest}, whose comment/string blanking this class reuses) for the
 * manual AR/AP balance adjustment.
 *
 * <ol>
 *   <li>Entries: in {@code ArApController} the methods carrying {@code CounterpartyAmountWriteGate.requireBalanceChange}
 *       are exactly submit / approve / batch approve, and each calls it before reaching the service. Reject and
 *       batch reject do not change the balance and must not carry it (口径 3), so the set is compared for equality.</li>
 *   <li>Closure: calls to {@code approveAdjustment} / {@code batchApproveAdjustments} exist only in the gated
 *       controller and the ledger service itself (batch -> single). Calls to {@code recordAdjustment} exist only in
 *       the gated controller, the ledger service, and the registered document-driven postings (returns, outsourcing,
 *       return follow-up resubmit: amount fixed by the source document; their approval goes through the gated
 *       approve). A new caller is red until it is gated or registered.</li>
 *   <li>Review P2-2 blind spot relevant here: no JPQL / SQL string in {@code src/main/java} updates a customer's or
 *       supplier's balance / credit limit / credit status column (that would move a balance with no setter for the
 *       CREDIT-WRITE closure to see and no adjustment row).</li>
 * </ol>
 */
class ManualAdjustmentAmountGateSourceContractTest {
    private static final Path MAIN = Path.of("src/main/java");
    private static final String GATE = "CounterpartyAmountWriteGate.requireBalanceChange(";
    private static final String CONTROLLER = "com/cretas/aims/controller/finance/ArApController.java";
    private static final String LEDGER = "com/cretas/aims/service/finance/impl/ArApServiceImpl.java";
    private static final String LEDGER_API = "com/cretas/aims/service/finance/ArApService.java";
    /** gated controller method -> the service call it must reach only after the gate. */
    private static final Map<String, String> GATED_ENTRIES = Map.of(
            "recordAdjustment", "arApService.recordAdjustment(",
            "approveAdjustment", "arApService.approveAdjustment(",
            "batchApproveAdjustments", "arApService.batchApproveAdjustments(",
            // SEC-ADJUST review P1: credit-notes supplier AP (lowers supplier.currentBalance + posts a voucher)
            "correctMisroutedOpeningAp", "openingInventoryService.correctMisroutedOpeningAp(");
    private static final String OPENING_API = "com/cretas/aims/service/inventory/OpeningInventoryService.java";
    private static final String OPENING_IMPL = "com/cretas/aims/service/inventory/impl/OpeningInventoryServiceImpl.java";
    private static final Pattern OPENING_AP_CALL =
            Pattern.compile("\\b(correctMisroutedOpeningAp|correctSingleOpeningAp|reverseOpeningPayable)\\s*\\(");
    private static final Set<String> UNGATED_ENTRIES = Set.of("rejectAdjustment", "batchRejectAdjustments");
    /** Adjustments raised by a business document with a document-fixed amount (approval stays gated). */
    private static final Set<String> DOCUMENT_POSTINGS = Set.of(
            "com/cretas/aims/service/inventory/impl/ReturnOrderServiceImpl.java",
            "com/cretas/aims/service/inventory/ReturnOrderFinancialFollowUpService.java",
            "com/cretas/aims/service/outsource/OutsourceService.java");
    private static final Pattern APPROVE_CALL = Pattern.compile("\\b(approveAdjustment|batchApproveAdjustments)\\s*\\(");
    private static final Pattern RECORD_CALL = Pattern.compile("\\brecordAdjustment\\s*\\(");
    private static final Pattern METHOD_HEAD = Pattern.compile(
            "(?:public|protected|private)\\s+(?:static\\s+)?(?:final\\s+)?[\\w<>\\[\\], .?]+?\\s+(\\w+)\\s*\\(");
    static final Pattern SQL_AMOUNT_UPDATE = Pattern.compile(
            "(?is)\\bupdate\\s+(?:customers?|suppliers?)\\b[^;]{0,40}?\\bset\\b[^;]{0,400}?"
                    + "\\b(?:current_balance|currentBalance|credit_limit|creditLimit|credit_status|creditStatus)\\b");

    @Test
    void submitApproveAndBatchApproveCarryTheBalanceGateBeforeTheServiceAndRejectDoesNot() throws IOException {
        String code = CounterpartyAmountWriteGateSourceContractTest.blank(
                Files.readString(MAIN.resolve(CONTROLLER), StandardCharsets.UTF_8));
        Map<String, String> methods = methods(code);
        assertThat(methods).as("controller methods found").containsKeys(
                "recordAdjustment", "approveAdjustment", "batchApproveAdjustments",
                "rejectAdjustment", "batchRejectAdjustments", "correctMisroutedOpeningAp");
        Set<String> gated = new TreeSet<>();
        List<String> violations = new ArrayList<>();
        for (var m : methods.entrySet()) {
            int gate = m.getValue().indexOf(GATE);
            if (gate < 0) continue;
            gated.add(m.getKey());
            String call = GATED_ENTRIES.getOrDefault(m.getKey(), "arApService.");
            int service = m.getValue().indexOf(call);
            if (service >= 0 && service < gate) violations.add(m.getKey() + " reaches the service before the gate");
        }
        assertThat(violations).isEmpty();
        assertThat(gated).as("ArApController methods carrying requireBalanceChange == submit/approve/batch approve"
                        + "/correct misrouted opening AP")
                .isEqualTo(new TreeSet<>(GATED_ENTRIES.keySet()));
        assertThat(gated).doesNotContainAnyElementsOf(UNGATED_ENTRIES);
        for (var entry : GATED_ENTRIES.entrySet()) {
            assertThat(methods.get(entry.getKey())).as(entry.getKey() + " calls the service").contains(entry.getValue());
        }
    }

    @Test
    void adjustmentSubmitAndApproveCallsAreConfinedToTheGatedControllerLedgerAndRegisteredPostings()
            throws IOException {
        List<String> violations = new ArrayList<>();
        int approveCalls = 0;
        int recordCalls = 0;
        for (Path file : javaFiles()) {
            String rel = MAIN.relativize(file).toString().replace('\\', '/');
            String code = CounterpartyAmountWriteGateSourceContractTest.blank(
                    Files.readString(file, StandardCharsets.UTF_8));
            Matcher approve = APPROVE_CALL.matcher(code);
            while (approve.find()) {
                approveCalls++;
                if (!Set.of(CONTROLLER, LEDGER, LEDGER_API).contains(rel)) {
                    violations.add(rel + ":" + line(code, approve.start()) + " " + approve.group(1));
                }
            }
            Matcher record = RECORD_CALL.matcher(code);
            while (record.find()) {
                recordCalls++;
                if (!Set.of(CONTROLLER, LEDGER, LEDGER_API).contains(rel) && !DOCUMENT_POSTINGS.contains(rel)) {
                    violations.add(rel + ":" + line(code, record.start()) + " recordAdjustment");
                }
            }
        }
        // positive reading: the scan sees the known controller / ledger / posting call sites
        assertThat(approveCalls).as("approve call sites seen").isGreaterThanOrEqualTo(6);
        assertThat(recordCalls).as("recordAdjustment call sites seen").isGreaterThanOrEqualTo(10);
        assertThat(violations).as("manual adjustment submitted/approved outside the gated controller "
                + "(gate it with CounterpartyAmountWriteGate.requireBalanceChange or register a document posting)")
                .isEmpty();
    }

    @Test
    void openingApCreditNoteIsReachableOnlyThroughTheGatedController() throws IOException {
        Map<String, Set<String>> allowed = Map.of(
                "correctMisroutedOpeningAp", Set.of(CONTROLLER, OPENING_API, OPENING_IMPL),
                "correctSingleOpeningAp", Set.of(OPENING_IMPL),
                "reverseOpeningPayable", Set.of(LEDGER, LEDGER_API, OPENING_IMPL));
        List<String> violations = new ArrayList<>();
        int calls = 0;
        for (Path file : javaFiles()) {
            String rel = MAIN.relativize(file).toString().replace('\\', '/');
            String code = CounterpartyAmountWriteGateSourceContractTest.blank(
                    Files.readString(file, StandardCharsets.UTF_8));
            Matcher m = OPENING_AP_CALL.matcher(code);
            while (m.find()) {
                calls++;
                if (!allowed.get(m.group(1)).contains(rel)) violations.add(rel + ":" + line(code, m.start()) + " " + m.group(1));
            }
        }
        // positive reading: controller call + declarations + orchestrator/self call + ledger call are seen
        assertThat(calls).as("opening AP correction call sites seen").isGreaterThanOrEqualTo(7);
        assertThat(violations).as("supplier AP credit note reachable outside the gated correct-misrouted-ap entry")
                .isEmpty();
    }

    @Test
    void noQueryStringUpdatesACounterpartyBalanceOrCreditColumn() throws IOException {
        List<String> violations = new ArrayList<>();
        int files = 0;
        for (Path file : javaFiles()) {
            files++;
            String rel = MAIN.relativize(file).toString().replace('\\', '/');
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            Matcher m = SQL_AMOUNT_UPDATE.matcher(raw);
            while (m.find()) violations.add(rel + ":" + line(raw, m.start()));
        }
        assertThat(files).as("java files scanned").isGreaterThan(500);
        assertThat(violations).as("query strings updating counterparty amount columns bypass both gates").isEmpty();
    }

    @Test
    void sqlScanFiresOnTheShapesItGuards() {
        for (String shape : List.of(
                "@Query(\"update Customer c set c.currentBalance = c.currentBalance + :d where c.id = :id\")",
                "jdbc.update(\"UPDATE suppliers SET \" + \"credit_limit = ? WHERE id = ?\")",
                "\"update customers\\n set name = ?, current_balance = ? where id = ?\"")) {
            assertThat(SQL_AMOUNT_UPDATE.matcher(shape).find()).as(shape).isTrue();
        }
        assertThat(SQL_AMOUNT_UPDATE.matcher("UPDATE customers SET name = ? WHERE id = ?; current_balance").find())
                .as("statement boundary").isFalse();
    }

    // ------------------------------------------------------------------ helpers

    /**
     * method name -> body. Parameter lists are skipped by paren matching (controller parameters carry annotations
     * with their own parentheses, e.g. {@code @RequestParam(required = false)}).
     */
    private static Map<String, String> methods(String code) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = METHOD_HEAD.matcher(code);
        int from = 0;
        while (m.find(from)) {
            int paren = 0;
            int close = -1;
            for (int i = m.end() - 1; i < code.length(); i++) {
                char c = code.charAt(i);
                if (c == '(') paren++;
                else if (c == ')' && --paren == 0) { close = i; break; }
            }
            if (close < 0) break;
            int open = close + 1;
            while (open < code.length() && code.charAt(open) != '{' && code.charAt(open) != ';') open++;
            if (open >= code.length() || code.charAt(open) == ';') { from = open + 1; continue; }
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
}
