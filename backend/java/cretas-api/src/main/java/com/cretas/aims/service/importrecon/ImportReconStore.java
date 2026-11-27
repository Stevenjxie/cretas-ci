package com.cretas.aims.service.importrecon;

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
                """, Boolean.class, factory));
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
                """, Boolean.class, factory, uploadId);
        if (Boolean.TRUE.equals(linked)) queue(factory);
    }

    void poll(ImportReconRows rows) {
        transaction.executeWithoutResult(status -> {
            List<String> factories = db.queryForList("""
                    SELECT factory_id FROM import_recon_queue ORDER BY queued_at
                     LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, String.class);
            if (factories.isEmpty()) return;
            String factory = factories.getFirst();
            Object savepoint = status.createSavepoint();
            try {
                measure(factory, rows);
            } catch (RuntimeException ex) {
                status.rollbackToSavepoint(savepoint);
                log.warn("Import reconciliation failed for factory {} ({})", factory, ex.getClass().getSimpleName());
                insertRun(factory, "FAILED", Result.unchecked(Reason.INCOMPLETE_SOURCE));
            }
            status.releaseSavepoint(savepoint);
            db.update("DELETE FROM import_recon_queue WHERE factory_id = ?", factory);
        });
    }

    private void measure(String factory, ImportReconRows reader) {
        Map<String, Profile> profiles = profiles(factory);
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
        if (active.size() > MAX_FILES || sheetCount > MAX_SHEETS) return Result.unchecked(Reason.INPUT_LIMIT);
        Set<Long> known = new HashSet<>();
        active.forEach(book -> book.sheets().forEach(sheet -> known.addAll(sheet.observed())));
        if (reader.hasUnverifiedSource(factory, profiles.keySet(), known)) return Result.unchecked(Reason.UNVERIFIED_UPLOAD);
        return compare(active, profiles, conversions(factory), tolerance(factory),
                (sheet, profile) -> reader.read(factory, sheet, profile));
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

    public record Run(String status, int checkedDays, int differences, int omitted,
                      List<Unchecked> unchecked, String checkedAt) {}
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
        if (profiles.isEmpty()) return new Summary("NOT_CONFIGURED", null, 0, List.of(), tolerance);
        List<Run> runs = db.query("""
                SELECT status, checked_days, differences, omitted, unchecked, checked_at
                  FROM import_recon_runs WHERE factory_id = ? ORDER BY id DESC LIMIT 1
                """, (rs, i) -> new Run(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                decode(rs.getString(5), new TypeReference<List<Unchecked>>() {}), rs.getString(6)), factory);
        Run run = runs.isEmpty() ? null : runs.getFirst();
        boolean pending = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM import_recon_queue WHERE factory_id = ?)
                """, Boolean.class, factory));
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
                        List.of(new Unchecked(null, null, Reason.UNVERIFIED_UPLOAD)), null);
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
