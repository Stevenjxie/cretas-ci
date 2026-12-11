"""Capture and restore a catalog snapshot for the Windows stage."""

import argparse
import asyncio
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys


HERE = Path(__file__).resolve().parent
INTENT_FIELDS = (
    "id intent_code intent_name intent_category business_type sensitivity_level required_roles "
    "required_permission quota_cost cache_ttl_minutes requires_approval keywords negative_keywords "
    "negative_keyword_penalty description example_queries negative_examples tool_name max_tokens is_active "
    "priority chart_type required_entities confidence_boost config_version semantic_domain semantic_action "
    "semantic_object semantic_path embedding"
).split()
SOURCES = {"SIM_GEN_20261003", "REWRITE_MOCKREST_20261029"}
SCOPES = {"", "GLOBAL"}
TABLES = {
    "intents": ("ai_intent_configs", INTENT_FIELDS),
    "examples": ("ai_intent_examples", "intent_code example_text embedding source".split()),
    "phrases": (
        "ai_intent_phrase_registry",
        "factory_id business_type normalized_text sample_text intent_code status source".split(),
    ),
    "lexicon": ("ai_entity_lexicon", "factory_id entity_type alias source".split()),
}
READBACK = """
WITH global_intents AS (
    SELECT intent_code, embedding FROM ai_intent_configs
    WHERE factory_id IS NULL AND is_active AND deleted_at IS NULL
)
SELECT count(*) AS active, count(embedding) AS "descriptionVectors",
       count(*) FILTER (WHERE embedding IS NOT NULL OR EXISTS (
           SELECT 1 FROM ai_intent_examples e
           WHERE e.intent_code = global_intents.intent_code AND e.embedding IS NOT NULL
       )) AS "intentsWithVectors",
       (SELECT count(*) FROM ai_intent_examples) AS examples,
       (SELECT count(embedding) FROM ai_intent_examples) AS "exampleVectors",
       (SELECT count(*) FROM ai_intent_phrase_registry
        WHERE status = 'APPROVED' AND factory_id IN ('', 'GLOBAL')) AS "approvedPhrases",
       (SELECT count(*) FROM ai_entity_lexicon WHERE factory_id IN ('', 'GLOBAL')) AS lexicon
FROM global_intents
"""
MIGRATION_CHANGES = """
SELECT DISTINCT ON (c.intent_code, change.kind) c.intent_code, change.kind, c.statement
FROM stage_catalog_audit.changes c
CROSS JOIN LATERAL (VALUES ('intent', c.activated), ('vector', c.vector_added)) change(kind, occurred)
WHERE change.occurred
ORDER BY c.intent_code, change.kind, c.event_id DESC
"""
# Natural keys (the tables' UNIQUE constraints) used to compare row sets, plus the stage-side
# queries that mirror the READBACK scope so counts and key sets describe the same rows.
ROW_KEYS = {
    "examples": ("intent_code", "example_text"),
    "phrases": ("factory_id", "business_type", "normalized_text"),
    "lexicon": ("factory_id", "entity_type", "alias"),
}
ROW_KEY_QUERIES = {
    "examples": "SELECT intent_code, example_text FROM ai_intent_examples",
    "phrases": "SELECT factory_id, business_type, normalized_text FROM ai_intent_phrase_registry "
               "WHERE status = 'APPROVED' AND factory_id IN ('', 'GLOBAL')",
    "lexicon": "SELECT factory_id, entity_type, alias FROM ai_entity_lexicon WHERE factory_id IN ('', 'GLOBAL')",
}
ROW_CHANGES = "SELECT kind, key, statement FROM stage_catalog_audit.row_changes"
ROW_LIST_LIMIT = 50
APPLIED_SQL = "SELECT DISTINCT version, script FROM public.flyway_schema_history WHERE success AND type = 'SQL'"


class CatalogError(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise CatalogError(reason)


def read_snapshot(raw):
    data = json.loads(raw)
    require(data["format"] == 1 and data["source"] == "cretas_prod_db", "snapshot_format")
    require(re.fullmatch(r"[0-9.]+", data["flyway"]), "snapshot_flyway")
    for key, (_, fields) in TABLES.items():
        require(all(set(row) == set(fields) for row in data[key]), f"{key}_projection")
    intents, examples = data["intents"], data["examples"]
    codes = {row["intent_code"] for row in intents}
    require(len(codes) == len(intents) and all(row["is_active"] is True for row in intents),
            "invalid_global_intents")
    require(all(row["intent_code"] in codes and row["source"] in SOURCES for row in examples),
            "non_platform_example")
    require(all(row["factory_id"] in SCOPES and row["status"] == "APPROVED"
                for row in data["phrases"]), "non_platform_phrase")
    require(all(row["factory_id"] in SCOPES for row in data["lexicon"]), "non_platform_lexicon")
    counts = {
        "active": len(intents),
        "descriptionVectors": sum(row["embedding"] is not None for row in intents),
        "examples": len(examples),
        "exampleVectors": sum(row["embedding"] is not None for row in examples),
        "approvedPhrases": len(data["phrases"]),
        "lexicon": len(data["lexicon"]),
    }
    require(counts == data["counts"] and counts["descriptionVectors"] and counts["exampleVectors"],
            "snapshot_counts")
    return data, {
        "version": hashlib.sha256(raw).hexdigest(),
        "productionFlyway": data["flyway"],
        "production": counts,
    }


def capture(path):
    host = os.environ.get("CRETAS_PROD_SSH") or "root@47.100.235.168"
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.@-]*", host), "invalid_capture_host")
    result = subprocess.run(
        ["ssh.exe", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o",
         "ConnectTimeout=10", "-o", "ServerAliveInterval=10", "-o", "ServerAliveCountMax=2", host,
         "bash -o pipefail -c 'sudo -n -u postgres env PGCLIENTENCODING=UTF8 "
         "PGOPTIONS=-cdefault_transaction_read_only=on "
         "psql -X -qAt -v ON_ERROR_STOP=1 -d cretas_prod_db | gzip -1'"],
        input=(HERE / "catalog-export.sql").read_bytes().replace(b"\r\n", b"\n"),
        capture_output=True,
    )
    require(result.returncode == 0, "read_only_capture_failed")
    raw = gzip.decompress(result.stdout).strip()
    _, summary = read_snapshot(raw)
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f"{path.name}.{os.getpid()}.tmp")
    try:
        temporary.write_bytes(raw)
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)
    return summary


async def load(connection, key, rows):
    table, fields = TABLES[key]
    columns = ", ".join(fields)
    # Explicit columns omit tenant scope from the intent insert, and let phrase/example IDs be local.
    timestamps = ", created_at, updated_at" if key == "intents" else ""
    values = ", now(), now()" if key == "intents" else ""
    await connection.execute(
        f"INSERT INTO public.{table} ({columns}{timestamps}) "
        f"SELECT {columns}{values} FROM jsonb_populate_recordset(NULL::public.{table}, $1::jsonb)",
        json.dumps(rows, ensure_ascii=False),
    )


def flyway_version(version):
    parts = [int(part) for part in version.split(".")]
    while parts and parts[-1] == 0:
        parts.pop()
    return tuple(parts)


def newer_migrations(applied, production_version, migration_dir):
    migrations = []
    for row in applied:
        version, script = row["version"], row["script"]
        if not version or not script:
            continue
        name = re.fullmatch(r"V([0-9._]+)__[^/\\]+\.sql", script)
        if (name and flyway_version(name[1].replace("_", ".")) == flyway_version(version)
                and flyway_version(version) > flyway_version(production_version)
                and (migration_dir / script).is_file()):
            migrations.append((version, script, (migration_dir / script).read_text(encoding="utf-8-sig")))
    return migrations


def statement_source(statement, migrations):
    # PostgreSQL sees the statement Flyway actually executes. Match the
    # whole statement against a single applied file, even when Flyway
    # records history through a separate PostgreSQL connection.
    statement = statement.replace("\r\n", "\n").strip().removesuffix(";").rstrip()
    if not statement:
        return None
    statement_pattern = re.compile(r"(?m)^[ \t]*" + re.escape(statement) + r"\s*;")
    matches = [(version, script) for version, script, sql in migrations if statement_pattern.search(sql)]
    if len(matches) == 1:
        version, script = matches[0]
        return {"version": version, "file": script}
    return None


def migration_sources(changes, applied, production_version, migration_dir):
    migrations = newer_migrations(applied, production_version, migration_dir)
    sources = {}
    for row in changes:
        source = statement_source(row["statement"], migrations)
        if source:
            sources[row["intent_code"], row["kind"]] = source
    return sources


def row_sources(changes, applied, production_version, migration_dir):
    """Map (table kind, key tuple) of audited stage inserts to the newer migration file that ran them."""
    migrations = newer_migrations(applied, production_version, migration_dir)
    cache, sources = {}, {}
    for row in changes:
        if row["statement"] not in cache:
            cache[row["statement"]] = statement_source(row["statement"], migrations)
        if cache[row["statement"]]:
            sources[row["kind"], tuple(row["key"])] = cache[row["statement"]]
    return sources


def compare_rows(data, stage_keys, sources, summary):
    """Compare examples/phrases/lexicon by natural key; returns (ok, count of migration-proven extras)."""
    ok, added_counts, files = True, {}, {}
    for kind, fields in ROW_KEYS.items():
        snapshot = {tuple(row[field] for field in fields) for row in data[kind]}
        stage = set(stage_keys[kind])
        extra = stage - snapshot
        proven = {key for key in extra if (kind, key) in sources}
        unproven, missing = extra - proven, snapshot - stage
        added_counts[kind] = len(proven)
        files[kind] = sorted({sources[kind, key]["file"] for key in proven})
        label = kind.capitalize()
        summary[f"missingSnapshot{label}"] = [list(key) for key in sorted(missing, key=repr)[:ROW_LIST_LIMIT]]
        summary[f"unprovenStageOnly{label}"] = [list(key) for key in sorted(unproven, key=repr)[:ROW_LIST_LIMIT]]
        summary[f"missingSnapshot{label}Count"] = len(missing)
        summary[f"stageOnly{label}Count"] = len(extra)
        summary[f"unprovenStageOnly{label}Count"] = len(unproven)
        ok = ok and not missing and not unproven
    summary["rowAdditionsFromMigrations"] = {
        kind: {"count": added_counts[kind], "files": files[kind]} for kind in ROW_KEYS}
    return ok, added_counts


def compare_catalog(data, summary, stage_by_code, canonical_codes, sources, stage_keys=None, row_changes=None):
    production_codes = {row["intent_code"] for row in data["intents"]}
    stage_codes = stage_by_code.keys()
    added = stage_codes - production_codes
    production_vectors = {row["intent_code"] for row in data["intents"] if row["embedding"] is not None}
    stage_vectors = {code for code, present in stage_by_code.items() if present}
    added_vectors = stage_vectors - production_vectors
    lost_vectors = production_vectors - stage_vectors
    new_intents = {code: sources[code, "intent"] for code in sorted(added) if (code, "intent") in sources}
    new_vectors = {code: sources[code, "vector"] for code in sorted(added_vectors) if (code, "vector") in sources}
    expected = dict(summary["production"])
    expected["active"] += len(new_intents)
    expected["descriptionVectors"] += len(new_vectors)
    rows_ok = True
    if stage_keys is not None:
        rows_ok, added_rows = compare_rows(data, stage_keys, row_changes or {}, summary)
        for kind, count in added_rows.items():
            expected["approvedPhrases" if kind == "phrases" else kind] += count
    mismatches = [key for key, count in expected.items() if summary["stage"][key] != count]
    summary.update(
        repositoryActive=len(canonical_codes),
        missingRepositoryIntents=sorted(canonical_codes - stage_codes),
        unexpectedRepositoryIntents=sorted(stage_codes - canonical_codes),
        productionOnlyIntents=sorted(production_codes - stage_codes),
        stageOnlyIntents=sorted(added),
        additionsFromMigrations=new_intents,
        unprovenStageOnlyIntents=sorted(added - new_intents.keys()),
        vectorsFromMigrations=new_vectors,
        unprovenVectorAdditions=sorted(added_vectors - new_vectors.keys()),
        lostProductionDescriptionVectors=sorted(lost_vectors),
        countMismatches=mismatches,
    )
    return rows_ok and not any(summary[key] for key in (
        "missingRepositoryIntents", "unexpectedRepositoryIntents", "productionOnlyIntents",
        "unprovenStageOnlyIntents", "unprovenVectorAdditions", "lostProductionDescriptionVectors",
        "countMismatches",
    ))


async def apply(data, summary, phase, canonical):
    import asyncpg

    connection = await asyncpg.connect(
        host="127.0.0.1", port=15436, user="stage_bootstrap", database="cretas_stage_db",
        password=os.environ["STAGE_CATALOG_PG_PASSWORD"], command_timeout=45,
    )
    try:
        root = await connection.fetchval("SHOW data_directory")
        expected = Path("C:/Users/Steve/cretas-stage-control/pgdata")
        require(Path(root).resolve() == expected.resolve(), "unexpected_stage_cluster")
        async with connection.transaction():
            if phase == "seed":
                await load(connection, "intents", data["intents"])
                count = await connection.fetchval(
                    "SELECT count(*) FROM ai_intent_configs WHERE factory_id IS NULL AND is_active")
                require(count == summary["production"]["active"], "incomplete_catalog_seed")
                await connection.execute((HERE / "catalog-migration-audit.sql").read_text(encoding="utf-8"))
                return summary
            for key in ("examples", "phrases", "lexicon"):
                await load(connection, key, data[key])
            summary["stage"] = dict(await connection.fetchrow(READBACK))
            canonical_raw = canonical.read_bytes()
            catalog = json.loads(canonical_raw)
            require(catalog["schema_version"] == 1, "canonical_catalog_format")
            canonical_codes = {row["intent_code"] for row in catalog["canonical_intents"]
                               if row["factory_id"] is None and row["is_active"] is True}
            stage_by_code = {row["intent_code"]: row["has_vector"] for row in await connection.fetch(
                "SELECT intent_code, embedding IS NOT NULL AS has_vector FROM ai_intent_configs "
                "WHERE factory_id IS NULL AND is_active AND deleted_at IS NULL")}
            migration_dir = canonical.parent.parent / "db" / "flyway"
            applied = await connection.fetch(APPLIED_SQL)
            sources = migration_sources(await connection.fetch(MIGRATION_CHANGES), applied, data["flyway"], migration_dir)
            stage_keys = {kind: [tuple(row) for row in await connection.fetch(query)]
                          for kind, query in ROW_KEY_QUERIES.items()}
            row_changes = row_sources(await connection.fetch(ROW_CHANGES), applied, data["flyway"], migration_dir)
            summary["repositoryCatalogSha256"] = hashlib.sha256(canonical_raw).hexdigest()
            ready = compare_catalog(
                data, summary, stage_by_code, canonical_codes, sources, stage_keys, row_changes)
            summary["status"] = "ready" if ready else "missing"
            await connection.execute(
                "DROP TRIGGER stage_catalog_migration_audit ON public.ai_intent_configs; "
                "DROP TRIGGER stage_catalog_row_audit ON public.ai_intent_examples; "
                "DROP TRIGGER stage_catalog_row_audit ON public.ai_intent_phrase_registry; "
                "DROP TRIGGER stage_catalog_row_audit ON public.ai_entity_lexicon; "
                "DROP SCHEMA stage_catalog_audit CASCADE"
            )
            return summary
    finally:
        await connection.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("phase", choices=("capture", "inspect", "seed", "verify"))
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("--canonical", type=Path)
    args = parser.parse_args()
    try:
        if args.phase == "capture":
            summary = capture(args.snapshot)
        else:
            data, summary = read_snapshot(args.snapshot.read_bytes())
            if args.phase in ("seed", "verify"):
                summary = asyncio.run(apply(data, summary, args.phase, args.canonical))
        print(json.dumps(summary, ensure_ascii=True))
        if summary.get("status") == "missing":
            return 1
    except FileNotFoundError:
        print(json.dumps({"issue": "catalog_snapshot_missing"}))
        return 1
    except Exception as error:
        issue = str(error) if isinstance(error, CatalogError) else type(error).__name__
        print(json.dumps({"issue": issue}))
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
