# LSMDEMO P2R8 workflow snapshot evidence

Run from the repository root. Keep the environment file, scan output and backup manifest outside Git. Use a new evidence filename on each run.

| Step | Command |
| --- | --- |
| Capture the baseline | `python -B scripts/demo-data/lsmdemo/p2r8/scan.py --host <production-ssh-host> --output <before.json>` |
| Verify the exact 18-name map and inspect dependencies | `python -B scripts/demo-data/lsmdemo/p2r8/preflight.py --prior-backup <p2r7-r2/backup.json> --output <preflight.json>` |
| Capture the API responses as the live LSMDEMO admin | `python -B scripts/demo-data/lsmdemo/p2r8/readback.py --env <ignored-env> --output <api-before.json>` |
| Export full rows to six CSVs under `/var/backups` | `python -B scripts/demo-data/lsmdemo/p2r8/backup.py --env <ignored-env> --baseline <before.json> --output <manifest.json>` |
| Check the strict database gate with tenant controls | `python -B scripts/demo-data/lsmdemo/p2r8/scan.py --host <production-ssh-host> --baseline <before.json> --output <after.json> --gate` |
| Check the strict API gate | `python -B scripts/demo-data/lsmdemo/p2r8/readback.py --env <ignored-env> --output <api-after.json> --gate` |

The scanner discovers public text, character, JSON and JSONB columns on tenant-owned tables and views in both databases. A relation with its own `factory_id` uses that column. Otherwise the scanner follows declared foreign keys, including composite keys and paths through multiple parent tables, until it reaches a tenant column. Ambiguous or unassigned matching child rows fail the gate. Other-tenant comparisons cover the six target tables, work processes, production plans, settlement labor, and matching rows on the discovered parent-owned relations. The two audit tables remain visible in scan results and are exempt from the zero-marker requirement.

The published graph, its content-addressed revision and the BOM copy form a pinned set. The workflow editor's draft endpoint creates a separate draft when the existing graph is published, and publishing can activate a new version and update bindings. Historical report JSON also includes a process-entry deduplication key. The scanner reports these values and markers in other fields even when a display-only patch would leave them intact. The scripts here capture evidence and complete-row backups for review.

Run the scanner regression with `python3 -B scripts/demo-data/lsmdemo/p2r8/test_scan.py -v` as a non-root Linux user with the PostgreSQL binary directory and `psql` available. It initializes and shuts down a private cluster, covers JSON and JSONB matches, and checks composite and multi-hop ownership, conflicting parent tenants, missing ownership, preserved step keys and outside-tenant drift.
