package com.cretas.aims.service.importrecon;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.cretas.aims.service.importrecon.ImportReconEngine.*;

@Component
@ConditionalOnProperty(name = "smartbi.postgres.enabled", havingValue = "true")
class ImportReconRows {
    private static final ObjectMapper HEADER_JSON = new ObjectMapper();
    private final JdbcTemplate db;
    private final TransactionTemplate snapshot;

    ImportReconRows(@Qualifier("smartbiPostgresDataSource") DataSource source) {
        db = new JdbcTemplate(source);
        db.setQueryTimeout(10);
        snapshot = new TransactionTemplate(new JdbcTransactionManager(source));
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    <T> T snapshot(Supplier<T> read) {
        return snapshot.execute(status -> read.get());
    }

    boolean active(String factory, Workbook book) {
        List<Long> ids = book.sheets().stream().flatMap(sheet -> sheet.observed().stream()).toList();
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM smart_bi_pg_excel_uploads
                               WHERE factory_id = ? AND id = ANY (?::bigint[]))
                """, Boolean.class, factory, idArray(ids)));
    }

    List<Row> read(String factory, Sheet sheet, Profile profile) {
        return db.query("""
                WITH chosen AS (
                    SELECT id, factory_id FROM smart_bi_pg_excel_uploads
                     WHERE factory_id = ? AND id = ANY (?::bigint[]) AND sheet_name = ?
                       AND upload_status = 'COMPLETED' AND row_count = ?
                     ORDER BY array_position(?::bigint[], id) LIMIT 1
                )
                SELECT COALESCE(r.row_index, -1), r.row_data ->> CAST(? AS text), r.row_data ->> CAST(? AS text),
                       r.row_data ->> CAST(? AS text), r.row_data ->> CAST(? AS text)
                  FROM chosen u JOIN smart_bi_dynamic_data r ON r.upload_id = u.id AND r.factory_id = u.factory_id
                 ORDER BY r.row_index LIMIT ?
                """, (rs, i) -> new Row(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                factory, idArray(sheet.readings()), sheet.name(), sheet.expectedRows(), idArray(sheet.readings()),
                profile.dateColumn(), profile.codeColumn(), profile.lotColumn(), profile.quantityColumn(), sheet.expectedRows() + 1);
    }

    List<SavedOutput> recordedUpload(String factory, RecordedScope scope) {
        if (scope.uploadId() == null) return List.of();
        List<Sheet> sheets = db.query("""
                SELECT sheet_name, row_count FROM smart_bi_pg_excel_uploads
                 WHERE factory_id = ? AND id = ? AND upload_status = 'COMPLETED'
                """, (rs, index) -> new Sheet(rs.getString(1), "", rs.getInt(2),
                List.of(scope.uploadId()), List.of(scope.uploadId())), factory, scope.uploadId());
        if (sheets.isEmpty() || sheets.getFirst().expectedRows() <= 0
                || sheets.getFirst().expectedRows() > MAX_ROWS_PER_SHEET) return null;
        Sheet sheet = sheets.getFirst();
        List<Row> rows = read(factory, sheet, scope.uploadProfile());
        if (rows.size() != sheet.expectedRows()) return null;
        var result = new ArrayList<SavedOutput>();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            var day = date(row.date());
            String code = row.code() == null ? "" : row.code().strip();
            if (row.index() != i || day == null || code.isEmpty() || code.length() > 100) return null;
            result.add(new SavedOutput(day, code, null, number(row.quantity()), Unit.KG));
        }
        return result;
    }

    boolean hasUnverifiedSource(String factory, Set<String> signatures, Set<Long> known) {
        // Java records its server-side parser signature; the Python async path records ordered headers.
        try (var headers = db.queryForStream("""
                SELECT context_info ->> 'reconHeaderSignature', context_info ->> 'reconWorkbookSignatures',
                       context_info ->> 'headers', context_info ->> 'reconWorkbookUnproven' = 'true'
                  FROM smart_bi_pg_excel_uploads
                 WHERE factory_id = ? AND upload_status = 'COMPLETED' AND NOT (id = ANY (?::bigint[]))
                   AND detected_table_type IS DISTINCT FROM 'AUTO_PRODUCTION'
                   AND (jsonb_exists(context_info, 'reconHeaderSignature')
                        OR jsonb_exists(context_info, 'reconWorkbookSignatures') OR jsonb_exists(context_info, 'headers')
                        OR context_info ->> 'reconWorkbookUnproven' = 'true')
                """, (rs, i) -> {
                    if (rs.getBoolean(4)) return true;
                    if (rs.getString(1) != null) return signatures.contains(rs.getString(1));
                    if (rs.getString(2) != null) return parseHeaderList(rs.getString(2)).stream().anyMatch(signatures::contains);
                    return signatures.contains(ImportReconHeader.signature(parseHeaderList(rs.getString(3))));
                },
                factory, idArray(known))) {
            return headers.anyMatch(Boolean::booleanValue);
        }
    }

    private static List<String> parseHeaderList(String value) {
        if (value == null) return List.of();
        try {
            List<String> result = HEADER_JSON.readValue(value, new TypeReference<List<String>>() {});
            return result == null ? List.of() : result;
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    private static String idArray(Collection<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }
}
