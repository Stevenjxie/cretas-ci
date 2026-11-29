package com.cretas.aims.service.factorydata;

import com.cretas.aims.service.factorydata.FactoryDataCatalog.Database;
import com.cretas.aims.service.factorydata.FactoryDataScope.TableScope;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.sql.Connection;
import java.sql.SQLException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Captures source-time PostgreSQL structure for an export package. */
public final class FactoryDataSchemaMetadata {
    static final String MISSING_DEPENDENCIES = "MISSING_FOREIGN_KEY_DEPENDENCIES";
    record SharedParentKey(Database database, String table, String column, String dataType) {}
    // The restore CLI contract test checks this set against its SHARED_PARENT_KEYS.
    static final Set<SharedParentKey> SHARED_PARENT_KEYS = Set.of(
            new SharedParentKey(Database.CRETAS, "factory_templates", "id", "bigint"),
            new SharedParentKey(Database.SMARTBI, "external_benchmark_source", "source_code", "character varying"));

    private FactoryDataSchemaMetadata() {}
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /**
     * {@code hex64Columns} ("table.column") is the preflight's record of sensitive columns whose CHECK was
     * accepted by {@link FactoryDataRedaction#isHex64DigestCheck}; writers emit the hex-64 marker for exactly
     * these columns so the gate and the writer cannot drift.
     */
    public record Snapshot(Map<String, Object> schema, Map<String, Object> migrations, Set<String> hex64Columns) {
        public Snapshot {
            hex64Columns = Set.copyOf(hex64Columns);
        }

        public Set<String> hex64Columns(String table) {
            String prefix = table + ".";
            return hex64Columns.stream().filter(key -> key.startsWith(prefix))
                    .map(key -> key.substring(prefix.length())).collect(Collectors.toUnmodifiableSet());
        }
    }
    private record InternalForeignKey(String child, String parent, String name) {}
    private record ConstraintMetadata(List<Map<String, Object>> descriptors, Set<InternalForeignKey> matchFull) {}

    /**
     * Reads metadata from the same repeatable-read source connection as the rows.
     * The returned data is descriptive only; it never claims that the destination
     * schema is compatible or silently fills in missing migration history.
     */
    public static Snapshot capture(Connection conn, Database database, String schema,
                                   List<TableScope> tables, String factoryId) throws SQLException {
        return capture(new FactoryDataPreflightQueries(conn), database, schema, tables, factoryId);
    }

    static Snapshot capture(FactoryDataPreflightQueries queries, Database database, String schema,
                            List<TableScope> tables, String factoryId) throws SQLException {
        return capture(queries, database, schema, tables, factoryId, false);
    }

    static Snapshot capture(FactoryDataPreflightQueries queries, Database database, String schema,
                            List<TableScope> tables, String factoryId, boolean recordMissingDependencies) throws SQLException {
        // The metadata queries use pg_get_* definitions.  Bind the schema and
        // pg_catalog explicitly so source descriptors do not depend on a
        // caller's mutable search_path.
        queries.query("SELECT set_config('search_path', quote_ident(?) || ', pg_catalog', true)",
                ps -> ps.setString(1, schema), rs -> null);
        Set<String> names = tables.stream().map(TableScope::table).collect(Collectors.toCollection(TreeSet::new));
        Map<String, TableScope> exportedTables = tables.stream().filter(table -> table.category().exported())
                .collect(Collectors.toMap(TableScope::table, table -> table));
        Map<String, Object> structure = new LinkedHashMap<>();
        structure.put("format", "cretas-factory-source-schema/2");
        structure.put("database", database.name());
        structure.put("sourceSchema", schema);
        structure.put("tables", tableScopes(tables));
        List<Map<String, Object>> constraintMetadata = readConstraints(queries, schema, names).descriptors();
        rejectCrossSchemaReferences(constraintMetadata, schema);
        Set<String> dependencyNames = constraintMetadata.stream()
                .map(c -> c.get("referencedTable"))
                .filter(java.util.Objects::nonNull)
                .map(String::valueOf)
                .filter(t -> !names.contains(t))
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> structureNames = new TreeSet<>(names);
        structureNames.addAll(dependencyNames);
        List<Map<String, Object>> columnMetadata = columns(queries, schema, structureNames);
        requireCompleteColumnMetadata(queries, schema, structureNames, columnMetadata);
        // Schema-only dependencies retain PK/UNIQUE definitions even when
        // this tenant needs no row from the referenced table.
        ConstraintMetadata allConstraints = readConstraints(queries, schema, structureNames);
        constraintMetadata = allConstraints.descriptors();
        rejectCrossSchemaReferences(constraintMetadata, schema);
        validateColumnTypes(columnMetadata);
        Set<String> hex64Columns = validateRedactionConstraints(queries, schema, columnMetadata, constraintMetadata);
        rejectMissingInternalParents(queries, database, schema, allConstraints, exportedTables, factoryId);
        structure.put("columns", columnMetadata);
        structure.put("constraints", constraintMetadata);
        List<Map<String, Object>> externalReferences = externalReferences(queries, schema,
                constraintMetadata, exportedTables, factoryId, recordMissingDependencies, database, columnMetadata);
        if (externalReferences.stream().anyMatch(row ->
                "REQUIRES_COMPATIBLE_DESTINATION_BASELINE".equals(row.get("action")))) {
            throw new IllegalStateException("导出表存在未随包提供的外部外键，拒绝生成可恢复包: " + externalReferences);
        }
        structure.put("externalReferences", externalReferences);
        structure.put("indexes", indexes(queries, schema, structureNames));
        structure.put("sequences", sequences(queries, schema));
        structure.put("triggers", triggers(queries, schema, structureNames));
        structure.put("dependencyTables", dependencyNames);
        structure.put("snapshot", snapshot(queries));
        structure.put("restoreContract", "COMPATIBLE_SCHEMA_REQUIRED");
        structure.put("restoreStatus", externalReferences.stream().anyMatch(FactoryDataSchemaMetadata::isMissingDependency)
                ? MISSING_DEPENDENCIES : "REQUIRES_PROTECTED_SCHEMA_BASELINE");
        structure.put("rawDdlIncluded", false);
        structure.put("coveredObjects", List.of("tables", "columns", "constraints", "indexes", "sequences", "triggers"));
        structure.put("fingerprintAlgorithm", "SHA-256");
        structure.put("fingerprint", fingerprint(structure));
        Map<String, Object> migrationMetadata = migrations(queries, database, schema);
        if (!Boolean.TRUE.equals(migrationMetadata.get("available"))
                || !(migrationMetadata.get("fingerprint") instanceof String fingerprint)
                || fingerprint.isBlank()) {
            throw new IllegalStateException("源库缺少可验证的 migration ledger，拒绝生成成功 manifest: " + database);
        }
        return new Snapshot(structure, migrationMetadata, hex64Columns);
    }

    private static List<Map<String, Object>> tableScopes(List<TableScope> tables) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TableScope table : tables) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("table", table.table());
            row.put("category", table.category().name());
            row.put("depth", table.depth());
            row.put("rows", table.rows());
            row.put("selection", table.selection().name());
            row.put("primaryKeyColumn", table.pkColumn());
            row.put("tenantColumns", table.tenantColumns());
            out.add(row);
        }
        return out;
    }

    private static void requireCompleteColumnMetadata(FactoryDataPreflightQueries queries, String schema, Set<String> tables,
                                                      List<Map<String, Object>> columns) throws SQLException {
        if (tables.isEmpty()) return;
        Map<String, Set<Object>> described = columns.stream().collect(Collectors.groupingBy(
                column -> (String) column.get("table"), Collectors.mapping(column -> column.get("column"), Collectors.toSet())));
        Set<String> unverified = new TreeSet<>(tables);
        // A non-owner can see only part of information_schema.columns. Compare
        // with the whole attribute inventory without reading any table rows.
        String sql = """
                SELECT relation.relname, attribute.attname
                FROM pg_catalog.pg_namespace namespace
                JOIN pg_catalog.pg_class relation ON relation.relnamespace = namespace.oid
                LEFT JOIN pg_catalog.pg_attribute attribute ON attribute.attrelid = relation.oid
                  AND attribute.attnum > 0 AND NOT attribute.attisdropped
                WHERE namespace.nspname = ? AND relation.relname IN (%s)
                """.formatted(placeholders(tables.size()));
        queries.query(sql, ps -> {
            ps.setString(1, schema);
            int index = 2;
            for (String table : tables) ps.setString(index++, table);
        }, rs -> {
            while (rs.next()) {
                String table = rs.getString(1);
                String column = rs.getString(2);
                unverified.remove(table);
                if (column != null && !described.getOrDefault(table, Set.of()).contains(column)) {
                    throw new IllegalStateException("表列描述不完整，拒绝生成可恢复包: " + table);
                }
            }
            return null;
        });
        if (!unverified.isEmpty()) {
            throw new IllegalStateException("无法从目录核实表列描述，拒绝生成可恢复包: " + unverified);
        }
    }

    private static void rejectMissingInternalParents(FactoryDataPreflightQueries queries, Database database, String schema,
            ConstraintMetadata constraints, Map<String, TableScope> exported, String factoryId) throws SQLException {
        Map<InternalForeignKey, List<Map<String, Object>>> foreignKeys = new LinkedHashMap<>();
        for (Map<String, Object> constraint : constraints.descriptors()) {
            if (!"FOREIGN KEY".equals(constraint.get("type"))) continue;
            TableScope child = exported.get(constraint.get("table"));
            TableScope parent = exported.get(constraint.get("referencedTable"));
            if (child == null || parent == null || child.rows() == 0) continue;
            var key = new InternalForeignKey(child.table(), parent.table(), (String) constraint.get("name"));
            foreignKeys.computeIfAbsent(key, ignored -> new ArrayList<>()).add(constraint);
        }
        Map<InternalForeignKey, Long> missing = new LinkedHashMap<>();
        for (var fk : foreignKeys.entrySet()) {
            InternalForeignKey key = fk.getKey();
            var child = queries.read(() -> FactoryDataScopeResolver.ownedRows(queries.connection(),
                    exported.get(key.child()), factoryId, "c."));
            var parent = queries.read(() -> FactoryDataScopeResolver.ownedRows(queries.connection(),
                    exported.get(key.parent()), factoryId, "p."));
            StringJoiner referenced = new StringJoiner(" AND ");
            // MATCH FULL exempts only an entirely NULL key. A partial NULL
            // reaches the anti-join and cannot match all parent components.
            StringJoiner nonNull = new StringJoiner(constraints.matchFull().contains(key) ? " OR " : " AND ", "(", ")");
            for (Map<String, Object> pair : fk.getValue()) {
                String childColumn = "c." + FactoryDataScopeResolver.q((String) pair.get("column"));
                String parentColumn = "p." + FactoryDataScopeResolver.q((String) pair.get("referencedColumn"));
                referenced.add(parentColumn + " = " + childColumn);
                nonNull.add(childColumn + " IS NOT NULL");
            }
            String qualifier = FactoryDataScopeResolver.q(schema) + ".";
            String sql = "SELECT count(*) FROM " + qualifier + FactoryDataScopeResolver.q(key.child())
                    + " c WHERE (" + child.sql() + ") AND " + nonNull
                    + " AND NOT EXISTS (SELECT 1 FROM " + qualifier + FactoryDataScopeResolver.q(key.parent())
                    + " p WHERE (" + parent.sql() + ") AND " + referenced + ")";
            List<Object> params = new ArrayList<>(child.params());
            params.addAll(parent.params());
            long count = queries.query(sql, ps -> FactoryDataScopeResolver.bind(ps, params), rs -> {
                rs.next();
                return rs.getLong(1);
            });
            if (count != 0) missing.put(key, count);
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(database + " 库存在包内外键父行未选中，拒绝导出: " + missing);
        }
    }

    private static List<Map<String, Object>> columns(FactoryDataPreflightQueries queries, String schema, Set<String> tables)
            throws SQLException {
        if (tables.isEmpty()) return List.of();
        String sql = "SELECT c.table_name, c.column_name, c.ordinal_position, c.data_type, c.udt_name, c.is_nullable, "
                + "column_default, character_maximum_length, numeric_precision, numeric_scale, datetime_precision, "
                + "c.is_identity, c.identity_generation, c.is_generated, c.generation_expression, "
                + "format_type(pa.atttypid, pa.atttypmod) AS type_signature, "
                + "EXISTS(SELECT 1 FROM pg_depend d JOIN pg_extension e ON e.oid=d.refobjid "
                + "WHERE d.classid='pg_type'::regclass AND d.objid=pa.atttypid AND d.deptype='e' "
                + "AND e.extname='vector') AS extension_vector_type "
                + "FROM information_schema.columns c "
                + "LEFT JOIN pg_namespace pn ON pn.nspname = c.table_schema "
                + "LEFT JOIN pg_class pc ON pc.relnamespace = pn.oid AND pc.relname = c.table_name "
                + "LEFT JOIN pg_attribute pa ON pa.attrelid = pc.oid AND pa.attname = c.column_name AND NOT pa.attisdropped "
                + "WHERE c.table_schema = ? AND c.table_name IN ("
                + placeholders(tables.size()) + ") ORDER BY c.table_name, c.ordinal_position";
        return queries.query(sql, ps -> {
            int i = 1;
            ps.setString(i++, schema);
            for (String table : tables) ps.setString(i++, table);
        }, rs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            while (rs.next()) {
                if ("USER-DEFINED".equals(rs.getString("data_type"))
                        && "vector".equals(rs.getString("udt_name"))
                        && !rs.getBoolean("extension_vector_type")) {
                    throw new IllegalStateException("当前列不是 pgvector 扩展拥有的类型，拒绝生成包: "
                            + rs.getString("table_name") + "." + rs.getString("column_name"));
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("table", rs.getString("table_name"));
                row.put("column", rs.getString("column_name"));
                row.put("ordinal", rs.getInt("ordinal_position"));
                row.put("dataType", rs.getString("data_type"));
                row.put("udtName", rs.getString("udt_name"));
                row.put("nullable", "YES".equals(rs.getString("is_nullable")));
                row.put("defaultFingerprint", sha256Text(rs.getString("column_default")));
                row.put("characterMaxLength", rs.getObject("character_maximum_length"));
                row.put("numericPrecision", rs.getObject("numeric_precision"));
                row.put("numericScale", rs.getObject("numeric_scale"));
                row.put("datetimePrecision", rs.getObject("datetime_precision"));
                row.put("identity", "YES".equals(rs.getString("is_identity")));
                row.put("identityGeneration", rs.getString("identity_generation"));
                row.put("generated", "ALWAYS".equals(rs.getString("is_generated")));
                row.put("generationFingerprint", sha256Text(rs.getString("generation_expression")));
                row.put("typeSignatureFingerprint", sha256Text(rs.getString("type_signature")));
                out.add(row);
            }
            return out;
        });
    }

    static List<Map<String, Object>> constraints(FactoryDataPreflightQueries queries, String schema, Set<String> tables)
            throws SQLException {
        return readConstraints(queries, schema, tables).descriptors();
    }

    private static ConstraintMetadata readConstraints(FactoryDataPreflightQueries queries, String schema, Set<String> tables)
            throws SQLException {
        if (tables.isEmpty()) return new ConstraintMetadata(List.of(), Set.of());
        // information_schema.table_constraints hides constraints from SELECT-only roles.
        // NOT NULL is represented by the column metadata for this descriptor shape.
        String sql = """
                SELECT child.relname AS table_name, pc.conname AS constraint_name,
                       CASE pc.contype WHEN 'f' THEN 'FOREIGN KEY' WHEN 'p' THEN 'PRIMARY KEY'
                         WHEN 'u' THEN 'UNIQUE' WHEN 'c' THEN 'CHECK' END AS constraint_type,
                       child_column.attname AS column_name, key_column.ordinality::integer AS ordinal_position,
                       parent.relname AS referenced_table, parent_column.attname AS referenced_column,
                       CASE pc.confupdtype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT' WHEN 'c' THEN 'CASCADE'
                         WHEN 'n' THEN 'SET NULL' WHEN 'd' THEN 'SET DEFAULT' END AS update_rule,
                       CASE pc.confdeltype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT' WHEN 'c' THEN 'CASCADE'
                         WHEN 'n' THEN 'SET NULL' WHEN 'd' THEN 'SET DEFAULT' END AS delete_rule,
                       parent_namespace.nspname AS referenced_schema,
                       md5(pg_get_constraintdef(pc.oid)) AS definition_fingerprint, pc.confmatchtype AS match_type
                FROM pg_catalog.pg_constraint pc
                JOIN pg_catalog.pg_class child ON child.oid = pc.conrelid
                JOIN pg_catalog.pg_namespace child_namespace ON child_namespace.oid = child.relnamespace
                LEFT JOIN LATERAL unnest(pc.conkey) WITH ORDINALITY key_column(attnum, ordinality) ON pc.contype <> 'c'
                LEFT JOIN pg_catalog.pg_attribute child_column ON child_column.attrelid = child.oid
                  AND child_column.attnum = key_column.attnum AND NOT child_column.attisdropped
                LEFT JOIN pg_catalog.pg_class parent ON pc.contype = 'f' AND parent.oid = pc.confrelid
                LEFT JOIN pg_catalog.pg_namespace parent_namespace ON parent_namespace.oid = parent.relnamespace
                LEFT JOIN pg_catalog.pg_attribute parent_column ON parent_column.attrelid = parent.oid
                  AND parent_column.attnum = pc.confkey[key_column.ordinality::integer] AND NOT parent_column.attisdropped
                WHERE pc.contype IN ('f', 'p', 'u', 'c')
                  AND child_namespace.nspname = ? AND child.relname IN (%s)
                """.formatted(placeholders(tables.size()));
        return queries.query(sql, ps -> {
            int i = 1;
            ps.setString(i++, schema);
            for (String table : tables) ps.setString(i++, table);
        }, rs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            Set<InternalForeignKey> matchFull = new java.util.HashSet<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("table", rs.getString("table_name"));
                row.put("name", rs.getString("constraint_name"));
                row.put("type", rs.getString("constraint_type"));
                row.put("column", rs.getString("column_name"));
                row.put("ordinal", rs.getObject("ordinal_position"));
                row.put("referencedTable", rs.getString("referenced_table"));
                row.put("referencedSchema", rs.getString("referenced_schema"));
                row.put("referencedColumn", rs.getString("referenced_column"));
                row.put("updateRule", rs.getString("update_rule"));
                row.put("deleteRule", rs.getString("delete_rule"));
                row.put("definitionFingerprint", rs.getString("definition_fingerprint"));
                if ("FOREIGN KEY".equals(row.get("type"))) {
                    if (row.values().stream().anyMatch(java.util.Objects::isNull)) {
                        throw new IllegalStateException("外键目录描述不完整，拒绝导出: "
                                + row.get("table") + "." + row.get("name"));
                    }
                    String matchType = rs.getString("match_type");
                    if ("f".equals(matchType)) {
                        matchFull.add(new InternalForeignKey((String) row.get("table"),
                                (String) row.get("referencedTable"), (String) row.get("name")));
                    } else if (!"s".equals(matchType)) {
                        throw new IllegalStateException("外键匹配类型不受支持，拒绝导出: "
                                + row.get("table") + "." + row.get("name"));
                    }
                }
                out.add(row);
            }
            out.sort(java.util.Comparator.comparing((Map<String, Object> row) -> String.valueOf(row.get("table")))
                    .thenComparing(row -> String.valueOf(row.get("name")))
                    .thenComparing(row -> String.valueOf(row.get("column")))
                    .thenComparing(row -> String.valueOf(row.get("ordinal")))
                    .thenComparing(row -> String.valueOf(row.get("referencedColumn"))));
            return new ConstraintMetadata(out, matchFull);
        });
    }

    private static List<Map<String, Object>> indexes(FactoryDataPreflightQueries queries, String schema, Set<String> tables)
            throws SQLException {
        if (tables.isEmpty()) return List.of();
        String sql = "SELECT t.relname AS table_name, i.relname AS index_name, x.indisunique, x.indisprimary, "
                + "x.indisvalid, md5(pg_get_indexdef(i.oid)) AS index_fingerprint, "
                + "array_remove(array_agg(a.attname ORDER BY k.ordinality), NULL) AS columns "
                + "FROM pg_class t JOIN pg_namespace n ON n.oid = t.relnamespace "
                + "JOIN pg_index x ON x.indrelid = t.oid JOIN pg_class i ON i.oid = x.indexrelid "
                + "LEFT JOIN LATERAL unnest(x.indkey) WITH ORDINALITY k(attnum, ordinality) ON TRUE "
                + "LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum "
                + "WHERE n.nspname = ? AND t.relname IN (" + placeholders(tables.size()) + ") "
                + "GROUP BY t.relname, i.relname, i.oid, x.indisunique, x.indisprimary, x.indisvalid "
                + "ORDER BY t.relname, i.relname";
        return queries.query(sql, ps -> {
            int i = 1;
            ps.setString(i++, schema);
            for (String table : tables) ps.setString(i++, table);
        }, rs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("table", rs.getString("table_name"));
                row.put("name", rs.getString("index_name"));
                row.put("unique", rs.getBoolean("indisunique"));
                row.put("primary", rs.getBoolean("indisprimary"));
                row.put("valid", rs.getBoolean("indisvalid"));
                row.put("fingerprint", rs.getString("index_fingerprint"));
                java.sql.Array indexColumns = rs.getArray("columns");
                row.put("columns", indexColumns == null ? List.of()
                        : java.util.Arrays.asList((Object[]) indexColumns.getArray()));
                out.add(row);
            }
            return out;
        });
    }

    private static List<Map<String, Object>> sequences(FactoryDataPreflightQueries queries, String schema) throws SQLException {
        String sql = "SELECT s.sequence_name, s.data_type, s.start_value, s.minimum_value, s.maximum_value, "
                + "s.increment, s.cycle_option, p.cache_size, p.last_value, t.relname AS owned_table, a.attname AS owned_column "
                + "FROM information_schema.sequences s JOIN pg_namespace sn ON sn.nspname = s.sequence_schema "
                + "JOIN pg_class seq ON seq.relnamespace = sn.oid AND seq.relname = s.sequence_name "
                + "LEFT JOIN pg_sequences p ON p.schemaname = s.sequence_schema AND p.sequencename = s.sequence_name "
                + "LEFT JOIN pg_depend d ON d.objid = seq.oid AND d.deptype = 'a' "
                + "LEFT JOIN pg_class t ON t.oid = d.refobjid "
                + "LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = d.refobjsubid "
                + "WHERE s.sequence_schema = ? ORDER BY s.sequence_name";
        return queries.query(sql, ps -> ps.setString(1, schema), rs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", rs.getString("sequence_name"));
                row.put("dataType", rs.getString("data_type"));
                row.put("startValue", rs.getString("start_value"));
                row.put("minimumValue", rs.getString("minimum_value"));
                row.put("maximumValue", rs.getString("maximum_value"));
                row.put("increment", rs.getString("increment"));
                row.put("cycle", rs.getString("cycle_option"));
                row.put("cacheSize", rs.getObject("cache_size"));
                row.put("lastValue", rs.getObject("last_value"));
                String sequence = rs.getString("sequence_name");
                String stateSql = "SELECT is_called FROM "
                        + FactoryDataScopeResolver.q(schema) + "." + FactoryDataScopeResolver.q(sequence);
                row.put("isCalled", queries.query(stateSql, state -> state.next() && state.getBoolean(1)));
                row.put("ownedTable", rs.getString("owned_table"));
                row.put("ownedColumn", rs.getString("owned_column"));
                out.add(row);
            }
            return out;
        });
    }

    private static Map<String, Object> migrations(FactoryDataPreflightQueries queries, Database database, String schema)
            throws SQLException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", "cretas-factory-source-migrations/2");
        out.put("sourceSchema", schema);
        out.put("snapshot", snapshot(queries));
        String ledger = null;
        for (String candidate : database == Database.SMARTBI
                ? List.of("smartbi_migrations", "smartbi_schema_history", "flyway_schema_history")
                : List.of("flyway_schema_history", "cretas_schema_history")) {
            boolean found = queries.query("SELECT to_regclass(?)",
                    ps -> ps.setString(1, schema + "." + candidate), rs -> {
                        rs.next();
                        return rs.getString(1) != null;
                    });
            if (found) {
                ledger = candidate;
                break;
            }
        }
        if (ledger == null) {
            out.put("available", false);
            out.put("reason", "SOURCE_MIGRATION_TABLE_ABSENT");
            return out;
        }
        out.put("ledgerTable", ledger);
        String qualified = FactoryDataScopeResolver.q(schema) + "." + FactoryDataScopeResolver.q(ledger);
        if ("smartbi_migrations".equals(ledger)) {
            out.put("ledgerKind", "SMARTBI");
            String smartbiSql = "SELECT filename, version, checksum, applied_at, applied_by, duration_ms FROM "
                    + qualified + " ORDER BY applied_at, filename";
            return queries.query(smartbiSql, rs -> {
                List<Map<String, Object>> rows = new ArrayList<>();
                int rank = 0;
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("installedRank", ++rank);
                    row.put("version", rs.getString("version"));
                    row.put("description", rs.getString("filename"));
                    row.put("type", "SMARTBI");
                    row.put("script", rs.getString("filename"));
                    row.put("checksum", rs.getObject("checksum"));
                    row.put("installedBy", rs.getString("applied_by"));
                    row.put("installedOn", rs.getTimestamp("applied_at"));
                    row.put("executionTime", rs.getInt("duration_ms"));
                    row.put("success", true);
                    rows.add(row);
                }
                out.put("available", true);
                out.put("rows", rows);
                out.put("fingerprintAlgorithm", "SHA-256");
                out.put("fingerprint", fingerprint(rows));
                return out;
            });
        }
        out.put("ledgerKind", "FLYWAY");
        String sql = "SELECT installed_rank, version, description, type, script, checksum, installed_by, "
                + "installed_on, execution_time, success FROM " + qualified + " ORDER BY installed_rank";
        return queries.query(sql, rs -> {
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("installedRank", rs.getInt("installed_rank"));
                row.put("version", rs.getString("version"));
                row.put("description", rs.getString("description"));
                row.put("type", rs.getString("type"));
                row.put("script", rs.getString("script"));
                row.put("checksum", rs.getObject("checksum"));
                row.put("installedBy", rs.getString("installed_by"));
                row.put("installedOn", rs.getTimestamp("installed_on"));
                row.put("executionTime", rs.getInt("execution_time"));
                row.put("success", rs.getBoolean("success"));
                rows.add(row);
            }
            out.put("available", true);
            out.put("rows", rows);
            out.put("fingerprintAlgorithm", "SHA-256");
            out.put("fingerprint", fingerprint(rows));
            return out;
        });
    }

    private static Map<String, Object> snapshot(FactoryDataPreflightQueries queries) throws SQLException {
        String sql = "SELECT current_database(), pg_current_snapshot()::text, txid_current(), clock_timestamp()::text";
        return queries.query(sql, rs -> {
            rs.next();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("database", rs.getString(1));
            out.put("pgSnapshot", rs.getString(2));
            out.put("transactionId", rs.getLong(3));
            out.put("capturedAt", rs.getString(4));
            out.put("crossDatabaseAtomic", false);
            return out;
        });
    }

    private static String fingerprint(Object value) {
        try {
            Object fingerprintValue = value;
            if (value instanceof Map<?, ?> source) {
                Map<String, Object> stable = new LinkedHashMap<>();
                source.forEach((key, item) -> {
                    if (!("fingerprint".equals(key) || "snapshot".equals(key) || "tables".equals(key))) {
                        stable.put(String.valueOf(key), item);
                    }
                });
                if (source.get("tables") instanceof List<?> tableList) {
                    List<Map<String, Object>> tables = new ArrayList<>();
                    for (Object item : tableList) {
                        if (!(item instanceof Map<?, ?> table)) continue;
                        Map<String, Object> stableTable = new LinkedHashMap<>();
                        table.forEach((key, tableValue) -> {
                            if (!("rows".equals(key) || "depth".equals(key))) {
                                stableTable.put(String.valueOf(key), tableValue);
                            }
                        });
                        tables.add(stableTable);
                    }
                    stable.put("tables", tables);
                }
                fingerprintValue = stable;
            }
            byte[] bytes = JSON.writeValueAsBytes(fingerprintValue);
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("生成源结构指纹失败", e);
        }
    }

    private static List<Map<String, Object>> triggers(FactoryDataPreflightQueries queries, String schema, Set<String> tables)
            throws SQLException {
        if (tables.isEmpty()) return List.of();
        String sql = "SELECT c.relname AS table_name, t.tgname, p.proname AS function_name, "
                + "md5(pg_get_functiondef(t.tgfoid)) AS function_fingerprint, "
                + "md5(pg_get_triggerdef(t.oid)) AS trigger_fingerprint "
                + "FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_proc p ON p.oid = t.tgfoid "
                + "WHERE n.nspname = ? AND NOT t.tgisinternal AND c.relname IN (" + placeholders(tables.size()) + ") "
                + "ORDER BY c.relname, t.tgname";
        return queries.query(sql, ps -> {
            int i = 1;
            ps.setString(i++, schema);
            for (String table : tables) ps.setString(i++, table);
        }, rs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("table", rs.getString("table_name"));
                row.put("name", rs.getString("tgname"));
                row.put("function", rs.getString("function_name"));
                row.put("functionFingerprint", rs.getString("function_fingerprint"));
                row.put("triggerFingerprint", rs.getString("trigger_fingerprint"));
                out.add(row);
            }
            return out;
        });
    }

    /** Returns the sensitive columns ("table.column") whose CHECK is the accepted hex-64 shape. */
    private static Set<String> validateRedactionConstraints(FactoryDataPreflightQueries queries, String schema,
                                                     List<Map<String, Object>> columns,
                                                     List<Map<String, Object>> constraints) {
        Map<String, Map<String, Object>> columnsByKey = new java.util.HashMap<>();
        for (Map<String, Object> c : columns) columnsByKey.put(c.get("table") + "." + c.get("column"), c);
        Set<String> hex64Columns = new TreeSet<>();
        Map<String, Integer> types = new java.util.HashMap<>();
        Set<String> sensitive = new java.util.HashSet<>();
        for (Map<String, Object> c : columns) {
            types.put(c.get("table") + "." + c.get("column"), jdbcType(String.valueOf(c.get("dataType"))));
            Integer type = types.get(c.get("table") + "." + c.get("column"));
            if (type != null && FactoryDataCatalog.shouldRedactColumn(String.valueOf(c.get("table")),
                    String.valueOf(c.get("column")), type, null)) {
                sensitive.add(c.get("table") + "." + c.get("column"));
            }
        }
        boolean changed;
        do {
            changed = false;
            for (Map<String, Object> c : constraints) {
                if (!"FOREIGN KEY".equals(c.get("type"))) continue;
                String referenced = c.get("referencedTable") + "." + c.get("referencedColumn");
                String local = c.get("table") + "." + c.get("column");
                if (sensitive.contains(referenced)) changed |= sensitive.add(local);
            }
        } while (changed);
        for (Map<String, Object> column : columns) {
            String key = column.get("table") + "." + column.get("column");
            if (sensitive.contains(key) && (Boolean.TRUE.equals(column.get("generated"))
                    || Boolean.TRUE.equals(column.get("identity")))) {
                throw new IllegalStateException("凭证列为生成列或 identity，无法安全恢复: " + key);
            }
        }
        Map<String, Set<String>> primaryColumns = new java.util.HashMap<>();
        for (Map<String, Object> constraint : constraints) {
            if ("PRIMARY KEY".equals(constraint.get("type"))) {
                primaryColumns.computeIfAbsent(constraint.get("table") + "." + constraint.get("name"),
                        ignored -> new java.util.HashSet<>()).add(String.valueOf(constraint.get("column")));
            }
        }
        for (Map<String, Object> c : constraints) {
            String type = String.valueOf(c.get("type"));
            String key = c.get("table") + "." + c.get("column");
            if ("PRIMARY KEY".equals(type) && sensitive.contains(key)
                    && primaryColumns.get(c.get("table") + "." + c.get("name")).size() != 1) {
                throw new IllegalStateException("凭证列参与复合主键，无法安全恢复: " + key);
            }
            // A standalone textual credential PK uses the same stable,
            // package-scoped HMAC as a UNIQUE credential column. Type, width
            // and CHECK safety gates still apply. Credential FK aliases must
            // refuse until the writer binds their shared redaction identity.
            if (!"FOREIGN KEY".equals(type)) continue;
            if (sensitive.contains(key)) {
                throw new IllegalStateException("凭证列或其外键别名参与外键，无法安全恢复: " + key);
            }
        }
        Set<String> sensitiveColumns = sensitive;
        String checkSql = "SELECT tc.table_name, tc.constraint_name, pg_get_constraintdef(pc.oid) "
                + "FROM information_schema.table_constraints tc "
                + "JOIN pg_class rel ON rel.relname = tc.table_name "
                + "JOIN pg_namespace ns ON ns.oid = rel.relnamespace AND ns.nspname = tc.table_schema "
                + "JOIN pg_constraint pc ON pc.conrelid = rel.oid AND pc.conname = tc.constraint_name "
                + "WHERE tc.table_schema = ? AND tc.constraint_type = 'CHECK'";
        var checks = new FactoryDataPreflightQueries(
                queries.connection(), "无法读取 CHECK 约束安全形状", queries.failures());
        try {
            checks.query(checkSql, ps -> ps.setString(1, schema), rs -> {
                while (rs.next()) {
                    String table = rs.getString(1);
                    String definition = rs.getString(3);
                    if (definition == null) continue;
                    for (String sensitiveColumn : sensitiveColumns) {
                        String[] parts = sensitiveColumn.split("\\.", 2);
                        if (parts.length == 2 && parts[0].equals(table)
                                && java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])"
                                + java.util.regex.Pattern.quote(parts[1])
                                + "(?![A-Za-z0-9_])", java.util.regex.Pattern.CASE_INSENSITIVE)
                                .matcher(definition).find()) {
                            // Narrow allowlist: only "col IS NULL OR col ~ '^[0-9a-f]{64}$'" on
                            // varchar(>=64). The writer then emits the package-keyed HMAC hex marker,
                            // which provably satisfies it. Every other CHECK still refuses.
                            Map<String, Object> column = columnsByKey.get(sensitiveColumn);
                            if (column != null && FactoryDataRedaction.isHex64DigestCheck(parts[1], definition,
                                    String.valueOf(column.get("dataType")), column.get("characterMaxLength"))) {
                                hex64Columns.add(sensitiveColumn);
                                continue;
                            }
                            throw new IllegalStateException("敏感列参与 CHECK 约束，无法证明脱敏后仍满足: "
                                    + table + "." + parts[1]);
                        }
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("无法读取 CHECK 约束安全形状", e);
        }
        return hex64Columns;
    }

    /**
     * The package has one typed JSON wire format.  PostgreSQL extension types
     * (vector, user-defined domains with no explicit codec, etc.) must stop the
     * export before a manifest is emitted; converting them with getString would
     * produce a package which cannot be restored without silently changing data.
     */
    private static void validateColumnTypes(List<Map<String, Object>> columns) {
        for (Map<String, Object> column : columns) {
            String dataType = String.valueOf(column.get("dataType"));
            String udtName = String.valueOf(column.get("udtName"));
            if ("ARRAY".equalsIgnoreCase(dataType)
                    && !Set.of("_int4", "_int8", "_text").contains(udtName.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException("导出表含未绑定数组类型，拒绝生成包: "
                        + column.get("table") + "." + column.get("column") + " (" + udtName + ")");
            }
            if ("USER-DEFINED".equalsIgnoreCase(dataType)
                    && !"vector".equalsIgnoreCase(udtName)) {
                throw new IllegalStateException("导出表含未绑定 PostgreSQL 扩展/自定义类型，拒绝生成包: "
                        + column.get("table") + "." + column.get("column") + " (" + udtName + ")");
            }
            int jdbcType = jdbcType(dataType);
            if (FactoryDataCatalog.shouldRedactColumn(String.valueOf(column.get("table")),
                    String.valueOf(column.get("column")), jdbcType,
                    column.get("numericScale") instanceof Number n ? n.intValue() : null)
                    && !isTextualDataType(dataType)) {
                throw new IllegalStateException("敏感列不是文本类型，拒绝生成可恢复包: "
                        + column.get("table") + "." + column.get("column") + " (" + dataType + ")");
            }
        }
    }

    private static boolean isTextualDataType(String dataType) {
        return Set.of("character varying", "text", "varchar",
                "nvarchar", "national character varying")
                .contains(dataType.toLowerCase(java.util.Locale.ROOT));
    }

    private static void rejectCrossSchemaReferences(List<Map<String, Object>> constraints, String schema) {
        for (Map<String, Object> constraint : constraints) {
            if ("FOREIGN KEY".equals(constraint.get("type"))
                    && !schema.equals(constraint.get("referencedSchema"))) {
                throw new IllegalStateException("跨 schema 外键无法绑定安全恢复基线: "
                        + constraint.get("table") + "." + constraint.get("column"));
            }
        }
    }

    private static List<Map<String, Object>> externalReferences(FactoryDataPreflightQueries queries, String schema,
            List<Map<String, Object>> constraints, Map<String, TableScope> exportedTables,
            String factoryId, boolean recordMissingDependencies, Database database,
            List<Map<String, Object>> columns) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<InternalForeignKey, Long> foreignKeyWidths = constraints.stream()
                .filter(c -> "FOREIGN KEY".equals(c.get("type")))
                .collect(Collectors.groupingBy(FactoryDataSchemaMetadata::foreignKey, Collectors.counting()));
        for (Map<String, Object> c : constraints) {
            if (!"FOREIGN KEY".equals(c.get("type")) || c.get("referencedTable") == null) continue;
            String referenced = String.valueOf(c.get("referencedTable"));
            if (exportedTables.containsKey(referenced)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("table", c.get("table"));
            row.put("constraint", c.get("name"));
            row.put("column", c.get("column"));
            row.put("referencedTable", referenced);
            row.put("referencedSchema", c.get("referencedSchema"));
            row.put("referencedColumn", c.get("referencedColumn"));
            row.put("action", "REQUIRES_COMPATIBLE_DESTINATION_BASELINE");
            TableScope child = exportedTables.get(c.get("table"));
            if (child != null && factoryId != null && !factoryId.isBlank() && c.get("column") != null) {
                FactoryDataScopeResolver.Where owned = queries.read(() ->
                        FactoryDataScopeResolver.ownedRows(queries.connection(), child, factoryId));
                String query = "SELECT count(*) FROM " + FactoryDataScopeResolver.q(schema) + "."
                        + FactoryDataScopeResolver.q(child.table()) + " WHERE (" + owned.sql() + ") AND "
                        + FactoryDataScopeResolver.q(String.valueOf(c.get("column"))) + " IS NOT NULL";
                long referencingRows = queries.query(query, ps -> FactoryDataScopeResolver.bind(ps, owned.params()),
                        rs -> {
                            rs.next();
                            return rs.getLong(1);
                        });
                row.put("factoryId", factoryId);
                row.put("referencingRows", referencingRows);
                if (referencingRows == 0) row.put("action", "SCHEMA_ONLY_ZERO_REFERENCES");
                // Non-NULL on one component does not prove that a composite FK
                // references a row. Keep refusing ambiguous composite dependencies.
                else if (recordMissingDependencies && foreignKeyWidths.get(foreignKey(c)) == 1L
                        && isRegisteredSharedParent(database, referenced, c.get("referencedColumn"), columns)) {
                    row.put("action", "DEPENDENCY_ROWS_NOT_INCLUDED");
                }
            }
            out.add(row);
        }
        return out;
    }

    private static boolean isRegisteredSharedParent(Database database, String table, Object column,
                                                     List<Map<String, Object>> columns) {
        if (!(column instanceof String columnName)) return false;
        return columns.stream().filter(item -> table.equals(item.get("table")) && columnName.equals(item.get("column")))
                .anyMatch(item -> SHARED_PARENT_KEYS.contains(new SharedParentKey(database, table,
                        columnName, (String) item.get("dataType"))));
    }

    private static InternalForeignKey foreignKey(Map<String, Object> constraint) {
        return new InternalForeignKey((String) constraint.get("table"),
                (String) constraint.get("referencedTable"), (String) constraint.get("name"));
    }

    private static boolean isMissingDependency(Map<String, Object> reference) {
        return "DEPENDENCY_ROWS_NOT_INCLUDED".equals(reference.get("action"));
    }

    private static int jdbcType(String dataType) {
        return switch (dataType) {
            case "boolean" -> java.sql.Types.BOOLEAN;
            case "smallint" -> java.sql.Types.SMALLINT;
            case "integer" -> java.sql.Types.INTEGER;
            case "bigint" -> java.sql.Types.BIGINT;
            case "numeric" -> java.sql.Types.NUMERIC;
            case "decimal" -> java.sql.Types.DECIMAL;
            case "real" -> java.sql.Types.REAL;
            case "double precision" -> java.sql.Types.DOUBLE;
            case "date" -> java.sql.Types.DATE;
            case "time without time zone" -> java.sql.Types.TIME;
            case "time with time zone" -> java.sql.Types.TIME_WITH_TIMEZONE;
            case "timestamp without time zone" -> java.sql.Types.TIMESTAMP;
            case "timestamp with time zone" -> java.sql.Types.TIMESTAMP_WITH_TIMEZONE;
            case "bytea" -> java.sql.Types.LONGVARBINARY;
            case "array" -> java.sql.Types.ARRAY;
            case "json", "jsonb", "uuid" -> java.sql.Types.OTHER;
            default -> java.sql.Types.VARCHAR;
        };
    }

    private static String sha256Text(String value) {
        if (value == null) return null;
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("生成字段指纹失败", e);
        }
    }

    private static String placeholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }
}
