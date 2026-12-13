package com.cretas.aims.service.importrecon;

import com.cretas.aims.config.datasource.SmartBIPostgresTenantScope;

import com.cretas.aims.service.production.FormalFinishedOutputScope;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static com.cretas.aims.service.importrecon.ImportReconEngine.*;

@Component
@Slf4j
public class ImportReconStore {
    private static final int MAX_FILES = 500;
    private static final int MAX_SHEETS = 1000;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;

    @Autowired(required = false)
    private ImportReconRows liveRows;

    public ImportReconStore(@Qualifier("primaryDataSource") DataSource source, ObjectMapper json) {
        db = new JdbcTemplate(source);
        db.setQueryTimeout(10);
        db.setFetchSize(50);
        transaction = new TransactionTemplate(new JdbcTransactionManager(source));
        this.json = json;
    }

    boolean configured(String factory) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM import_recon_source_profiles
                               WHERE factory_id = ? AND enabled AND independent)
                    OR EXISTS(SELECT 1 FROM import_recon_recorded_scope WHERE factory_id = ? AND enabled)
                """, Boolean.class, factory, factory));
    }

    void register(String factory, Workbook workbook) {
        transaction.executeWithoutResult(status -> {
            queue(factory);
            List<List<Sheet>> previous = db.query("""
                    SELECT sheets FROM import_recon_workbooks WHERE factory_id = ? AND file_hash = ?
                    """, (rs, i) -> decode(rs.getString(1), new TypeReference<List<Sheet>>() {}), factory, workbook.hash());
            List<Sheet> sheets = mergeSheets(workbook.sheets(), previous.isEmpty() ? List.of() : previous.getFirst());
            db.update("""
                    INSERT INTO import_recon_workbooks(factory_id, file_hash, file_name, sheets)
                    VALUES (?, ?, ?, CAST(? AS jsonb))
                    ON CONFLICT (factory_id, file_hash) DO UPDATE
                     SET file_name = EXCLUDED.file_name, sheets = EXCLUDED.sheets
                    """, factory, workbook.hash(), workbook.name(), encode(sheets));
        });
    }

    private static List<Sheet> mergeSheets(List<Sheet> latest, List<Sheet> previous) {
        Map<String, Sheet> byName = new LinkedHashMap<>();
        previous.forEach(sheet -> byName.put(sheet.name(), sheet));
        for (Sheet current : latest) {
            byName.merge(current.name(), current, (before, after) -> new Sheet(after.name(), after.signature(),
                    after.expectedRows(), union(after.readings(), before.readings()), union(after.observed(), before.observed())));
        }
        return List.copyOf(byName.values());
    }

    private static List<Long> union(List<Long> latest, List<Long> previous) {
        Set<Long> ids = new LinkedHashSet<>(latest);
        ids.addAll(previous);
        return List.copyOf(ids);
    }

    void queue(String factory) {
        db.update("""
                INSERT INTO import_recon_queue(factory_id) VALUES (?)
                ON CONFLICT (factory_id) DO UPDATE SET queued_at = now()
                """, factory);
    }

    void changed(String factory, long uploadId) {
        if (!configured(factory)) return;
        Boolean linked = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM import_recon_workbooks WHERE factory_id = ?
                    AND sheets @> jsonb_build_array(jsonb_build_object('observed', jsonb_build_array(?::bigint))))
                    OR EXISTS(SELECT 1 FROM import_recon_recorded_scope
                        WHERE factory_id = ? AND enabled AND day_upload_id = ?)
                """, Boolean.class, factory, uploadId, factory, uploadId);
        if (Boolean.TRUE.equals(linked)) queue(factory);
    }

    void poll(ImportReconRows rows) {
        transaction.executeWithoutResult(status -> {
            db.update("""
                    INSERT INTO import_recon_queue(factory_id)
                    SELECT s.factory_id FROM import_recon_recorded_scope s
                     WHERE s.enabled AND NOT EXISTS (SELECT 1 FROM import_recon_queue q WHERE q.factory_id = s.factory_id)
                       AND NOT EXISTS (SELECT 1 FROM import_recon_runs r
                            WHERE r.factory_id = s.factory_id AND r.recorded_differences IS NOT NULL)
                    ORDER BY s.factory_id LIMIT 1 ON CONFLICT DO NOTHING
                    """);
            List<String> factories = db.queryForList("""
                    SELECT factory_id FROM import_recon_queue ORDER BY queued_at
                     LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, String.class);
            if (factories.isEmpty()) return;
            String factory = factories.getFirst();
            RecordedScope scope = recordedScope(factory);
            Object savepoint = status.createSavepoint();
            try {
                SmartBIPostgresTenantScope.forScheduledFactory(factory, () -> {
                    measure(factory, rows, scope);
                    return null;
                });
            } catch (RuntimeException ex) {
                status.rollbackToSavepoint(savepoint);
                log.warn("Import reconciliation failed for factory {} ({})", factory, ex.getClass().getSimpleName());
                if (scope == null) insertRun(factory, "FAILED", Result.unchecked(Reason.INCOMPLETE_SOURCE));
                else insertRecordedRun(factory, "FAILED", RecordedResult.unchecked(Reason.INCOMPLETE_SOURCE));
            }
            status.releaseSavepoint(savepoint);
            db.update("DELETE FROM import_recon_queue WHERE factory_id = ?", factory);
        });
    }

    private void measure(String factory, ImportReconRows reader, RecordedScope scope) {
        Map<String, Profile> profiles = profiles(factory);
        if (scope != null) {
            RecordedResult result = reader.snapshot(() -> measureRecorded(factory, reader, profiles, scope));
            insertRecordedRun(factory, result.status(), result);
            return;
        }
        if (profiles.isEmpty()) return;
        Result result = reader.snapshot(() -> measureSnapshot(factory, reader, profiles));
        long run = insertRun(factory, result.status(), result);
        if (!result.differences().isEmpty()) {
            db.batchUpdate("""
                    INSERT INTO import_recon_diffs(factory_id, biz_date, product_code, evidence, first_run_id, last_run_id)
                    VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?)
                    ON CONFLICT (factory_id, biz_date, product_code)
                    DO UPDATE SET evidence = EXCLUDED.evidence, last_run_id = EXCLUDED.last_run_id, open = true
                    """, result.differences().stream()
                    .map(diff -> new Object[]{factory, diff.date(), diff.code(), encode(diff), run, run}).toList());
        }
        if (!result.matched().isEmpty()) {
            db.batchUpdate("""
                    UPDATE import_recon_diffs SET open = false, last_run_id = ?
                     WHERE factory_id = ? AND biz_date = ? AND product_code = ? AND open
                    """, result.matched().stream()
                    .map(key -> new Object[]{run, factory, key.date(), key.code()}).toList());
        }
    }

    private Result measureSnapshot(String factory, ImportReconRows reader, Map<String, Profile> profiles) {
        List<Workbook> active = activeWorkbooks(factory, reader);
        if (active == null) return Result.unchecked(Reason.INPUT_LIMIT);
        if (reader.hasUnverifiedSource(factory, profiles.keySet(), observed(active))) {
            return Result.unchecked(Reason.UNVERIFIED_UPLOAD);
        }
        return compare(active, profiles, conversions(factory), tolerance(factory),
                (sheet, profile) -> reader.read(factory, sheet, profile));
    }

    private List<Workbook> activeWorkbooks(String factory, ImportReconRows reader) {
        List<Workbook> active = new ArrayList<>();
        List<String> retired = new ArrayList<>();
        int sheetCount = 0;
        var scan = db.queryForStream("""
                SELECT file_hash, file_name, sheets FROM import_recon_workbooks WHERE factory_id = ?
                 ORDER BY file_hash
                """, (rs, i) -> new Workbook(rs.getString(1), rs.getString(2),
                decode(rs.getString(3), new TypeReference<List<Sheet>>() {})), factory);
        try (scan) {
            Iterator<Workbook> books = scan.iterator();
            while (books.hasNext()) {
                Workbook book = books.next();
                if (!reader.active(factory, book)) {
                    retired.add(book.hash());
                    continue;
                }
                active.add(book);
                sheetCount += book.sheets().size();
                if (active.size() > MAX_FILES || sheetCount > MAX_SHEETS) break;
            }
        }
        if (!retired.isEmpty()) {
            db.batchUpdate("DELETE FROM import_recon_workbooks WHERE factory_id = ? AND file_hash = ?",
                    retired.stream().map(hash -> new Object[]{factory, hash}).toList());
        }
        if (active.size() > MAX_FILES || sheetCount > MAX_SHEETS) return null;
        return active;
    }

    private static Set<Long> observed(List<Workbook> active) {
        Set<Long> known = new HashSet<>();
        active.forEach(book -> book.sheets().forEach(sheet -> known.addAll(sheet.observed())));
        return known;
    }

    private RecordedResult measureRecorded(String factory, ImportReconRows reader, Map<String, Profile> profiles,
                                           RecordedScope scope) {
        List<Workbook> active = activeWorkbooks(factory, reader);
        if (active == null) return RecordedResult.unchecked(Reason.INPUT_LIMIT);
        Set<Long> known = observed(active);
        if (scope.uploadId() != null) {
            known.add(scope.uploadId());
            active = active.stream().filter(book -> book.sheets().stream()
                    .noneMatch(sheet -> sheet.observed().contains(scope.uploadId()))).toList();
        }
        if (!profiles.isEmpty() && reader.hasUnverifiedSource(factory, profiles.keySet(), known)) {
            return RecordedResult.unchecked(Reason.UNVERIFIED_UPLOAD);
        }
        List<SavedOutput> production = productionOutput(factory, scope);
        if (production.size() > MAX_ROWS_PER_RUN) return RecordedResult.unchecked(Reason.INPUT_LIMIT);
        List<SavedOutput> upload = reader.recordedUpload(factory, scope);
        if (upload == null) return RecordedResult.unchecked(Reason.INCOMPLETE_SOURCE);
        return compareRecorded(scope, active, profiles, production, upload, conversions(factory), tolerance(factory),
                (sheet, profile) -> reader.read(factory, sheet, profile));
    }

    private RecordedScope recordedScope(String factory) {
        return db.query("""
                SELECT date_from, date_to, day_source_name, batch_source_name, day_upload_id,
                       day_upload_date_column, day_upload_code_column, day_upload_quantity_column
                  FROM import_recon_recorded_scope WHERE factory_id = ? AND enabled
                """, (rs, i) -> new RecordedScope(rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class),
                rs.getString(3), rs.getString(4), rs.getObject(5, Long.class),
                new Profile(Role.OUTPUT_BY_DAY, rs.getString(6), rs.getString(7), null, rs.getString(8), Unit.KG)),
                factory).stream().findFirst().orElse(null);
    }

    private List<SavedOutput> productionOutput(String factory, RecordedScope scope) {
        return db.query("""
                SELECT CAST(b.end_time AS date), pt.code, b.batch_number, b.good_quantity,
                       CASE WHEN lower(trim(b.unit)) IN ('kg', '公斤', '千克') THEN 'KG'
                            WHEN lower(trim(b.unit)) IN ('箱', 'box', 'boxes', 'case', 'carton') THEN 'BOX' END
                  FROM production_batches b
                  LEFT JOIN product_types pt ON pt.factory_id = b.factory_id AND pt.id = b.product_type_id
                  LEFT JOIN production_plans p ON p.factory_id = b.factory_id AND p.id = b.production_plan_id
                 WHERE b.factory_id = ? AND b.deleted_at IS NULL AND b.status = 'COMPLETED'
                   AND b.end_time >= ? AND b.end_time < ?
                   AND NOT coalesce(b.is_trial, false) AND b.batch_type IS DISTINCT FROM 'CLERK_WIP'
                   AND b.settlement_reversal_log_id IS NULL
                   AND (b.production_plan_id IS NULL OR (p.status = 'COMPLETED' AND p.deleted_at IS NULL))
                """ + FormalFinishedOutputScope.SQL_PREDICATE + " ORDER BY b.id LIMIT ?", (rs, i) -> {
                    String code = rs.getString(2);
                    String batch = rs.getString(3);
                    String unit = rs.getString(5);
                    return new SavedOutput(rs.getObject(1, LocalDate.class), code == null ? "" : code.strip(),
                            batch == null || batch.isBlank() ? null : batch.strip(), rs.getBigDecimal(4),
                            unit == null ? null : Unit.valueOf(unit));
                }, factory, scope.from().atStartOfDay(), scope.to().plusDays(1).atStartOfDay(), MAX_ROWS_PER_RUN + 1);
    }

    Map<String, Profile> profiles(String factory) {
        return db.query("""
                SELECT header_signature, role, date_column, code_column, lot_column, quantity_column, unit
                  FROM import_recon_source_profiles WHERE factory_id = ? AND enabled AND independent
                """, rs -> {
            Map<String, Profile> result = new HashMap<>();
            while (rs.next()) result.put(rs.getString(1), new Profile(Role.valueOf(rs.getString(2)),
                    rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), Unit.valueOf(rs.getString(7))));
            return result;
        }, factory);
    }

    private Map<String, BigDecimal> conversions(String factory) {
        return db.query("""
                SELECT code, box_conversion_coefficient FROM product_types
                 WHERE factory_id = ? AND deleted_at IS NULL AND lower(unit) IN ('kg', '公斤', '千克')
                   AND lower(trim(level1_unit)) IN ('箱', 'box', 'boxes', 'case', 'carton')
                   AND box_conversion_coefficient > 0
                """, rs -> {
            Map<String, BigDecimal> result = new HashMap<>();
            Set<String> ambiguous = new HashSet<>();
            while (rs.next()) {
                if (result.putIfAbsent(rs.getString(1), rs.getBigDecimal(2)) != null) ambiguous.add(rs.getString(1));
            }
            ambiguous.forEach(result::remove);
            return result;
        }, factory);
    }

    private long insertRun(String factory, String state, Result result) {
        return Objects.requireNonNull(db.queryForObject("""
                INSERT INTO import_recon_runs(factory_id, status, checked_days, differences, omitted, unchecked)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb)) RETURNING id
                """, Long.class, factory, state, result.checkedDays(), result.found(),
                result.found() - result.differences().size(), encode(result.unchecked())));
    }

    private void insertRecordedRun(String factory, String state, RecordedResult result) {
        db.update("""
                INSERT INTO import_recon_runs(factory_id, status, checked_days, differences, omitted, unchecked,
                                             recorded_differences, checked_batches)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?)
                """, factory, state, result.checkedDays(), result.found(), result.found() - result.differences().size(),
                encode(result.unchecked()), encode(result.differences()), result.checkedBatches());
    }

    public record Run(String status, int checkedDays, int differences, int omitted,
                      List<Unchecked> unchecked, String checkedAt, int checkedBatches) {}
    public record Summary(String status, Run run, long openCount, List<Difference> differences,
                          ImportReconTolerance tolerance) {}

    private ImportReconTolerance tolerance(String factory) {
        List<String> settings = db.query("""
                SELECT production_settings FROM factory_settings WHERE factory_id = ? AND deleted_at IS NULL
                """, (rs, index) -> rs.getString(1), factory);
        return ImportReconTolerance.read(settings.isEmpty() ? null : settings.getFirst());
    }

    public Summary summary(String factory, LocalDate from, LocalDate to, String code) {
        Map<String, Profile> profiles = profiles(factory);
        ImportReconTolerance tolerance = tolerance(factory);
        if (recordedScope(factory) != null) return recordedSummary(factory, from, to, code, tolerance);
        if (profiles.isEmpty()) return new Summary("NOT_CONFIGURED", null, 0, List.of(), tolerance);
        List<Run> runs = db.query("""
                SELECT status, checked_days, differences, omitted, unchecked, checked_at
                  FROM import_recon_runs WHERE factory_id = ? AND recorded_differences IS NULL ORDER BY id DESC LIMIT 1
                """, (rs, i) -> new Run(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                decode(rs.getString(5), new TypeReference<List<Unchecked>>() {}), rs.getString(6), 0), factory);
        Run run = runs.isEmpty() ? null : runs.getFirst();
        boolean pending = pending(factory);
        if (!pending && liveRows != null && (run == null || !"FAILED".equals(run.status()))) {
            List<Long> known = db.queryForList("""
                    SELECT DISTINCT observed.value::bigint
                    FROM import_recon_workbooks w
                    CROSS JOIN LATERAL jsonb_array_elements(w.sheets) sheet
                    CROSS JOIN LATERAL jsonb_array_elements_text(sheet -> 'observed') observed
                    WHERE factory_id = ?
                    """, Long.class, factory);
            if (liveRows.hasUnverifiedSource(factory, profiles.keySet(), new HashSet<>(known))) {
                run = new Run("NOT_MEASURED", 0, 0, 0,
                        List.of(new Unchecked(null, null, Reason.UNVERIFIED_UPLOAD)), null, 0);
            }
        }
        String predicate = """
                 FROM import_recon_diffs WHERE factory_id = ? AND open AND biz_date BETWEEN ? AND ?
                   AND (CAST(? AS text) IS NULL OR product_code = ?)
                """;
        LocalDate start = from == null ? LocalDate.of(1, 1, 1) : from;
        LocalDate end = to == null ? LocalDate.of(9999, 12, 31) : to;
        Long count = db.queryForObject("SELECT count(*)" + predicate, Long.class, factory, start, end, code, code);
        List<Difference> diffs = db.query("SELECT evidence" + predicate + " ORDER BY biz_date DESC, product_code LIMIT ?",
                (rs, i) -> decode(rs.getString(1), new TypeReference<Difference>() {}), factory, start, end, code, code, MAX_DIFFERENCES);
        return new Summary(pending ? "PENDING" : run == null ? "NOT_MEASURED" : run.status(), run,
                Objects.requireNonNull(count), diffs, tolerance);
    }

    private boolean pending(String factory) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM import_recon_queue WHERE factory_id = ?)
                """, Boolean.class, factory));
    }

    private Summary recordedSummary(String factory, LocalDate from, LocalDate to, String code,
                                    ImportReconTolerance tolerance) {
        boolean pending = pending(factory);
        return db.query("""
                SELECT status, checked_days, differences, omitted, unchecked, checked_at,
                       checked_batches, recorded_differences
                  FROM import_recon_runs WHERE factory_id = ? AND recorded_differences IS NOT NULL
                 ORDER BY id DESC LIMIT 1
                """, (rs, i) -> {
                    List<Unchecked> warnings = decode(rs.getString(5), new TypeReference<List<Unchecked>>() {});
                    String state = rs.getString(1);
                    if ("NOT_MEASURED".equals(state) && warnings.stream().anyMatch(w -> w.reason() == Reason.MISSING_SOURCE)) {
                        state = "MISSING_SOURCE";
                    }
                    List<Difference> measured = decode(rs.getString(8), new TypeReference<List<Difference>>() {});
                    List<Difference> differences = measured.stream()
                            .filter(diff -> matches(diff.date(), diff.code(), from, to, code)).toList();
                    List<Unchecked> unchecked = warnings.stream()
                            .filter(item -> matches(item.date(), item.code(), from, to, code)).toList();
                    Run run = new Run(state, rs.getInt(2), rs.getInt(3), rs.getInt(4), unchecked, rs.getString(6), rs.getInt(7));
                    long count = from == null && to == null && code == null ? run.differences() : differences.size();
                    return new Summary(pending ? "PENDING" : state, run, count, differences, tolerance);
                }, factory).stream().findFirst().orElse(new Summary("PENDING", null, 0, List.of(), tolerance));
    }

    private static boolean matches(LocalDate date, String rowCode, LocalDate from, LocalDate to, String code) {
        return (date == null || (from == null || !date.isBefore(from)) && (to == null || !date.isAfter(to)))
                && (rowCode == null || code == null || code.equals(rowCode));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot encode reconciliation evidence", ex);
        }
    }

    private <T> T decode(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot decode reconciliation evidence", ex);
        }
    }
}
