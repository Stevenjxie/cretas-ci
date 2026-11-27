# Windows local release stage

Run these commands in PowerShell 7 from the orchestration worktree.

```powershell
git fetch origin main
$sha = git rev-parse origin/main
./scripts/stage/up.ps1 -Sha $sha
./scripts/stage/smoke.ps1 -Sha $sha
./scripts/stage/down.ps1
./scripts/stage/follow-main.ps1 -Register
```

The services listen only on loopback. Java uses port 11010 with a 2 GiB heap, Python uses port 18083 with a single worker, and the built Web Admin uses port 13010. The detached source tree is `C:/Users/Steve/cretas-stage`. Web dependencies are installed into that tree. The same machine's Redis uses logical database 15 for stage.

Stage runs the local native PostgreSQL distribution on loopback port 15436 under an owned data directory. It creates and resets only `cretas_stage_db` and `smartbi_stage_db` in that cluster. `down.ps1` stops the tracked processes and retains both databases. Optional `CRETAS_STAGE_PG_BIN` selects a PostgreSQL installation with pgvector. `CRETAS_STAGE_PYTHON` can select an existing interpreter with the target checkout's Python requirements installed. The default Java and Node come from PATH. Startup defers when available host memory is below 8 GiB or both Maven slots are occupied.

Java loads the checked-in schema-only baseline and uses Spring Boot's Flyway at the target SHA. The synthetic F006 seed extends the repository's F006 test fixture. The SmartBI runner verifies migration filenames and SHA-256 against its existing tracker and applies pending files in filename order. SmartBI also needs its pre-runner schema. If a historical table is missing from the checked-in bootstrap sources, `CRETAS_STAGE_SMARTBI_BASELINE` may point to an approved, offline schema-only SQL file. It may include the SmartBI migration tracker metadata for migrations proven to be applied to that schema. Keep all customer rows out of the artifact. The runner rejects checksum drift and stops on the first SQL error.

Model calls use the target commit's production allowlist and quota policy. Set `CRETAS_STAGE_LLM_APPROVED_DATE` to the current local date in `yyyy-MM-dd` format only after checking the accounts' current free-tier availability and stop-at-limit setting. Supply A and/or C credentials in `CRETAS_STAGE_LLM_ALIYUN_A_API_KEY` and `CRETAS_STAGE_LLM_ALIYUN_C_API_KEY`. The smoke records unmeasured questions when a ready, approved model configuration is unavailable. Stage database, JWT and fixture credentials are generated locally and protected with Windows DPAPI.

The smoke uses a fresh headed session at 1920×1080 with Chinese locale. It reuses the repository's F006 UI login helper and the local business acceptance requests for reporting, receipt and shipment. Evidence includes the exact plan, production batch and shipment IDs. Recall uses the creation preview endpoint with an in-browser mutation guard. The permission check requires a successful read by the admin and HTTP 403 for the viewer on the same F006 endpoint.

Read `D:/Temp/stage/<SHA>/manifest.json`, `smoke.json` and the timestamped folders under `shots/`. Exit codes are 0 for pass, 1 for a measured failure and 2 for an unmeasured result. Missing Python health prevents business checks and records zero executions.

Registration snapshots the scripts into `C:/Users/Steve/cretas-stage-control/runner` and schedules a hidden launcher every ten minutes in Steve's interactive session so headed Chromium can use that session. The scheduler follows exact `origin/main` and serializes stage operations. Use `follow-main.ps1 -Retry` to retry the current SHA after fixing an environmental blocker. Rerun registration to refresh the snapshot after script changes.

For release gating, read the last row of `D:/Temp/stage/ledger.tsv`. Require the exact intended SHA, current evidence and both `up=0` and `smoke=0`. New attempts append a provisional 2/2 row before doing work. The completion row supersedes it. The outbox receives `STAGE-RED-<SHA>.md` when a round fails or remains unmeasured.
