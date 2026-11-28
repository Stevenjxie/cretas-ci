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
                return summary
            for key in ("examples", "phrases", "lexicon"):
                await load(connection, key, data[key])
            summary["stage"] = dict(await connection.fetchrow(READBACK))
            catalog = json.loads(canonical.read_bytes())
            require(catalog["schema_version"] == 1, "canonical_catalog_format")
            canonical_codes = {row["intent_code"] for row in catalog["canonical_intents"]
                               if row["factory_id"] is None and row["is_active"] is True}
            stage_codes = {row["intent_code"] for row in await connection.fetch(
                "SELECT intent_code FROM ai_intent_configs "
                "WHERE factory_id IS NULL AND is_active AND deleted_at IS NULL")}
            summary["repositoryCatalogSha256"] = hashlib.sha256(canonical.read_bytes()).hexdigest()
            summary["repositoryActive"] = len(canonical_codes)
            summary["missingRepositoryIntents"] = sorted(canonical_codes - stage_codes)
            summary["stageOnlyIntents"] = sorted(stage_codes - {row["intent_code"] for row in data["intents"]})
            summary["productionOnlyIntents"] = sorted({row["intent_code"] for row in data["intents"]} - stage_codes)
            summary["countMismatches"] = [
                key for key in summary["production"] if summary["stage"][key] != summary["production"][key]
            ]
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
