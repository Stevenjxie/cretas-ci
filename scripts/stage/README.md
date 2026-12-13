# Windows local release stage

With cloud generation disabled, the Python router gives each local 27B
CHAT attempt up to 15 seconds (`LLM_LOCAL_27B_CHAT_TIMEOUT_S`) and each
INSIGHTS attempt up to 12 seconds (`LLM_LOCAL_27B_INSIGHTS_TIMEOUT_S`).
Use positive finite seconds. Invalid overrides restore the defaults.
Both nodes share a 26-second budget per chain, so a 15-second first
attempt leaves at most 11 seconds for failover. Shorter caller deadlines
still apply, including 13 seconds for related questions. For streams the
budget covers the wait for first content, not the entire response.

Run these commands in PowerShell 7.4 or later from the orchestration worktree.

```powershell
git fetch origin main
$sha = git rev-parse origin/main
./scripts/stage/up.ps1 -Sha $sha
./scripts/stage/smoke.ps1 -Sha $sha
./scripts/stage/down.ps1 -Component python
./scripts/stage/smoke.ps1 -Sha $sha
./scripts/stage/down.ps1
./scripts/stage/follow-main.ps1 -Register
```

The services listen only on loopback. Java uses port 11010 with a 2 GiB heap, Python uses port 18083 with a single worker, and the built Web Admin uses port 13010. The detached source tree is `C:/Users/Steve/cretas-stage`. Web dependencies are installed into that tree. The same machine's Redis uses logical database 15 for stage. The Windows Python launcher adapts the application's Unix leader file lock to a native Windows lock.

Stage Java uses production PostgreSQL log levels and disables Hibernate's direct SQL echo. This keeps concurrent requests from waiting on verbose writes to the redirected console.

Stage runs the local native PostgreSQL distribution on loopback port 15436 under an owned data directory. It creates and resets only `cretas_stage_db` and `smartbi_stage_db` in that cluster. `down.ps1` stops the tracked processes and retains both databases. `-Component python` stops only the healthy stage Python worker for the negative control. Optional `CRETAS_STAGE_PG_BIN` selects a PostgreSQL installation with pgvector. `CRETAS_STAGE_PYTHON` can select an existing interpreter with the target checkout's Python requirements installed. The default Java and Node come from PATH. Startup defers below 8 GiB of available memory. If a build is needed, it also defers while both Maven slots are occupied. It can reuse a build for the exact stage checkout after verifying the JAR and all Web dist file hashes against its recorded build.

Java loads the checked-in schema-only baseline and uses Spring Boot's Flyway at the target SHA. The synthetic F006 seed extends the repository's F006 test fixture. The SmartBI runner checks migration filenames and SHA-256 against its tracker and applies pending files in filename order. It rejects checksum drift and stops at the first SQL error.

The historical F006 fixture defines eight synthetic material batches with the obsolete `ACTIVE` status. Stage adapts those eight rows to `AVAILABLE` before loading, and fails if the expected fixture rows change; the original migration remains untouched.

To prepare the SmartBI historical prerequisite using an authorized source, run:

```powershell
./scripts/stage/capture-schema.ps1 -Database SmartBI
./scripts/stage/capture-schema.ps1 -SmartBiLegacySharedLinks
```

Both calls use the existing SSH and PostgreSQL peer-authenticated path. They stream a read-only `pg_dump --schema-only --no-owner --no-privileges` to `D:/Temp/stage/baseline/`. The first records the current public schema for inspection. The second captures the definition and constraints of `smart_bi_shared_links` and removes the four policies and RLS activation that `V20260502_04` applies locally. Stage loads the targeted prerequisite before replaying the repository migrations. On a fresh database, it runs the benchmark table migration before the earlier-dated weather seed that depends on it. Keep all exports outside Git. `-Database Java` captures the Java public schema for investigation if needed.

`CRETAS_STAGE_SMARTBI_BASELINE` may select an approved offline historical schema with a known migration boundary. Its tracker metadata must match that schema and contain only migrations proven to be applied there. A fresh production snapshot already contains later DDL and is unsuitable for historical replay in full.

### Platform intent catalog and retrieval

The target checkout's `factory-intent-catalog.json` is the versioned index of platform intents. The index does not contain the live permission metadata, description vectors or example vectors. Capture these fields from the approved production PostgreSQL peer-authenticated path:

```powershell
python ./scripts/stage/catalog.py capture D:/Temp/stage/baseline/platform-catalog.json
```

The capture runs one repeatable-read, read-only transaction in `cretas_prod_db`. It selects active global intents with a null or empty factory ID, vectors from the two platform-generated example sets, approved global phrases and global lexicon entries. The phrase and lexicon tables use non-null scope keys, so only empty or `GLOBAL` keys qualify. Staff audit fields, intent history and factory-scoped rows are excluded. Keep the capture outside Git. Reuse the same snapshot for paired runs. `CRETAS_STAGE_CATALOG_SNAPSHOT` can point to a saved snapshot. The manifest identifies it by SHA-256 and production Flyway version and identifies the checked-in index by its own SHA-256 after database readback.

Stage seeds intent configuration ahead of Java Flyway so migrations can update their existing targets. After Flyway creates the remaining tables, Stage loads the examples, approved phrases and lexicon. The final global active codes must equal the checked-in index and contain every production snapshot code. Stage accepts additional codes and description-vector coverage only when a local audit ties each addition to a successful SQL migration in the tested checkout with a version newer than the production snapshot. The manifest lists the codes and migration files and reports any unexplained differences. Loss of production description-vector coverage or changes to the example, phrase or lexicon counts fail verification. A recorded zero in the production capture is valid for either registry.

Stage checks for loopback listeners on 9090 (embedding) and 18191 (reranker) before startup and again before starting Python. It reuses existing listeners and opens a hidden, non-interactive OpenSSH forward through `aliyun-new` to the corresponding production loopback port when needed. The forwards use SSH keepalives and stay available across Stage restarts. Set `AI_RERANK_URL` to `http://127.0.0.1:18191/rerank` and supply `AI_RERANK_KEY` in the process or user environment. The optional `AI_RERANK_TIMEOUT_MS` defaults to 1500 ms. The protocol probes send fixed synthetic text, validate a 768-dimensional embedding and verify authenticated rerank scores. The Python matcher receives the probed settings through its process environment.

Catalog validation, tunnel startup and retrieval probes appear in `manifest.json`. A known missing dependency, invalid configuration or catalog discrepancy returns 1. An unavailable probe or other unmeasured prerequisite returns 2. Stage returns 0 only after the catalog and retrieval checks and the existing service health checks pass. Run the catalog check on the exact current-main release candidate, and refresh the snapshot when the platform catalog changes.

The F006 Ask path uses the candidate commit's Python matcher and production router. By default base generation uses Canada and decision calls keep the production chain. Set `LLM_ALIYUN_DECISION_ENABLED=0` to use local decisions too. Set `LLM_LOCAL_CANADA_API_KEY` for the existing tunnel and, if needed, `LLM_LOCAL_CANADA_BASE_URL` (loopback HTTP endpoint ending in `/v1`) and `LLM_LOCAL_27B_MODEL`. With both cloud paths off no Aliyun credentials are forwarded. The worker derives the permitted model set from `stage_allowed_pairs()` and applies the router's quota and model checks. See `backend/python/tests/test_stage_run_python_router_contract.py`.

Account B is included because production routes to B first (Steve approved B’s paid balance on stage on 2026-12-12). Only days approved via `CRETAS_STAGE_LLM_APPROVED_DATE` permit cloud calls. Set `LLM_ALIYUN_DECISION_URL` to include B’s workspace. To restore cloud generation set `LLM_ALIYUN_ENABLED=1`. For either cloud path: Supply `LLM_ALIYUN_A_API_KEY`, `LLM_ALIYUN_B_API_KEY`, `LLM_ALIYUN_C_API_KEY` and `LLM_ALIYUN_C_DECISION_URL` in the existing local process or user environment. Set `CRETAS_STAGE_LLM_APPROVED_DATE` to the current local date in `yyyy-MM-dd` format after checking the accounts' current free-tier availability and stop-at-limit setting. The C decision endpoint may be `dashscope.aliyuncs.com` or a Beijing `ws-*.maas.aliyuncs.com` workspace. Luna requires separate opt-in via `CRETAS_STAGE_ALLOW_CHOICE_MODEL=1`, approval for the day, `LLM_OPENAI_API_KEY` and a loopback `LLM_EGRESS_PROXY` (`socks5h://127.0.0.1:<port>`).

The smoke records each question as unmeasured when its configuration is unavailable. For a measured answer, `smoke.json` gives the model names observed by the Python router and `answerMs` from question submission to the rendered answer. Stage database, JWT, Java-to-Python and fixture credentials are generated locally and protected with Windows DPAPI.

The smoke uses a fresh headed session at 1920×1080 with Chinese locale. It reuses the repository's F006 UI login helper and the local business acceptance requests for reporting, receipt and shipment. Evidence includes the exact plan, production batch and shipment IDs. Recall uses the creation preview endpoint with an in-browser mutation guard. The permission check requires a successful read by the admin and HTTP 403 for the viewer on the same F006 admin rules endpoint.

Read `D:/Temp/stage/<SHA>/manifest.json`, `smoke.json` and the timestamped folders under `shots/`. Exit codes are 0 for pass, 1 for a measured failure and 2 for an unmeasured result. Missing Python health prevents business checks and records zero executions.

Registration snapshots the scripts into `C:/Users/Steve/cretas-stage-control/runner` and schedules a hidden launcher every ten minutes in Steve's interactive session so headed Chromium can use that session. The scheduler follows exact `origin/main` and serializes stage operations. Use `follow-main.ps1 -Retry` to retry the current SHA after fixing an environmental blocker. Rerun registration to refresh the snapshot after script changes.

At each of the two pre-release windows, run `./scripts/stage/follow-main.ps1 -Retry` when the planned release SHA is the current `origin/main`. Read the last row of `D:/Temp/stage/ledger.tsv`. Require that window's completed row for the exact planned SHA with `up=0` and `smoke=0`. Check the manifest for all three healthy services and the latest migrations, and the smoke result for 8/8 passes with three model and latency readouts. New attempts append a provisional 2/2 row before doing work. The completion row supersedes it. The outbox receives `STAGE-RED-<SHA>.md` when a round fails or remains unmeasured. If the train SHA is outside `origin/main`, run `up.ps1 -Sha <planned SHA>` and `smoke.ps1 -Sha <planned SHA>` and inspect that SHA's fresh evidence directly before using it for a release decision.
