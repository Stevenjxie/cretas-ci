# LSMDEMO P2R8 workflow snapshot evidence

Run from the repository root. Keep the environment file, scan output and backup manifest outside Git. Use a new evidence filename on each run.

| Step | Command |
| --- | --- |
| Capture the baseline | `python -B scripts/demo-data/lsmdemo/p2r8/scan.py --host <production-ssh-host> --output <before.json>` |
| Verify the exact 18-name map and inspect dependencies | `python -B scripts/demo-data/lsmdemo/p2r8/preflight.py --prior-backup <p2r7-r2/backup.json> --output <preflight.json>` |
| Capture the API responses as the live LSMDEMO admin | `python -B scripts/demo-data/lsmdemo/p2r8/readback.py --env <ignored-env> --output <api-before.json>` |
| Export full rows to six CSVs under `/var/backups` | `python -B scripts/demo-data/lsmdemo/p2r8/backup.py --env <ignored-env> --baseline <before.json> --output <manifest.json>` |
| Check the strict database gate with tenant controls | `python -B scripts/demo-data/lsmdemo/p2r8/scan.py --host <production-ssh-host> --baseline <before.json> --output <after.json> --gate` |
| Check the original P2R8 API gate | `python -B scripts/demo-data/lsmdemo/p2r8/readback.py --env <ignored-env> --output <api-after.json> --gate` |

The scanner discovers public text, character, JSON and JSONB columns on tenant-owned tables and views in both databases. A relation with its own `factory_id` uses that column. Otherwise the scanner follows declared foreign keys, including composite keys and paths through multiple parent tables, until it reaches a tenant column. Ambiguous or unassigned matching child rows fail the gate. Other-tenant marker comparisons cover the repair targets, exempt tables and columns, work processes, production plans, settlement labor, SmartBI dynamic data, and the discovered parent-owned relations. The remaining directly owned tables are scanned for LSMDEMO.

The published graph, its content-addressed revision and the BOM copy form a pinned set. The workflow editor's draft endpoint creates a separate draft when the existing graph is published, and publishing can activate a new version and update bindings. Historical report JSON also includes a process-entry deduplication key. The scanner reports these values and markers in other fields even when a display-only patch would leave them intact. The scripts here capture evidence and complete-row backups for review.

Run the scanner regression with `python3 -B scripts/demo-data/lsmdemo/p2r8/test_scan.py -v` as a non-root Linux user with the PostgreSQL binary directory and `psql` available. It initializes and shuts down a private cluster, covers JSON and JSONB matches, and checks composite and multi-hop ownership, conflicting parent tenants, missing ownership, preserved step keys and outside-tenant drift.

## P2R8-R2

| Step | Entry point under this directory |
| --- | --- |
| Inventory exact display-field matches, process identity dependencies and sample batches | `r2_names.py --work <private-P2-directory> --output <inventory.json>` |
| Preview or apply the display plan | `r2_apply.py --work <private-P2-directory> --env <ignored-env> --output <new-directory>` |
| Preview or publish the three template successors | `r2_publish.py --env <ignored-env> --output <new-directory>` |
| Record the six batch yields, order yield and trace | `r2_readback.py --env <ignored-env> --inventory <inventory.json> --output <new.json>` |
| Refresh and verify the tenant ETL | `r2_etl.py --env <ignored-env> --output <new-directory> --confirm LSMDEMO-DATA-1128-P2R8-R2` |

Prefix the entry points with `python -B`. The display and template commands require `--confirm LSMDEMO-DATA-1128-P2R8-R2` for production writes. They authenticate the tenant and save verified full-row CSVs before writing. The display transaction checks each source digest and JSON path, runs a rollback probe, and reads back every committed row digest. A trigger that changes a protected field or an unrecognized name remains visible as a pending row. Template publication uses the editor draft and publish-and-activate endpoints. The readback confirms exact workflow, activation and BOM identities, along with the started plan's existing pin.

The process report's plaintext step key feeds the unique source identity in `ProcessParamDeviationCaseService`, including its SHA-256 fallback. The three process-identity columns are exempt. Published revisions, historical BOM snapshots, audit and AI records, and the SmartBI product ID retain their requested exemptions. A former template's nodes become exempt only when a clean, newer published version is enabled for the same product. Unclassified SmartBI upload data remains visible to the gate.

Use a fresh baseline with this scanner version. For the second yield read, pass `--baseline <before.json>` for field-by-field comparison. Add `--require-clean-trace` to fail on a marker anywhere in the trace response. After an uncertain ETL submission, reconcile its recorded job before any retry. `r2_etl.py --readback-only` verifies the existing recorded job and creates no new job.

## P2R8-R3

Run `scan.py` for a fresh baseline, then run `r3_apply.py --env <ignored-env> --baseline <before.json> --output <preview-directory>`. Review the exact IDs, source masters and old names in `plan.json`. Run the same command with a new output directory, `--reviewed-plan <preview-directory>/plan.json` and `--confirm LSMDEMO-DATA-1128-P2R8-R3` to back up the 15 rows, run a rollback probe and apply. Finish with `scan.py --baseline <before.json> --gate` and a new output file.

The plan changes only `context_json.customerName`, `item_name` and the customer-name suffix of the two cash-receipt descriptions. The transaction checks the full pre-write row digest and verifies every protected field. It suppresses the two reviewed timestamp-only triggers inside the individual statements to preserve `updated_at`. The catalog guard rejects other user triggers, update rules and internal triggers other than foreign-key checks on untouched columns. The scanner keeps historical `smartbi_prod_db.smart_bi_dynamic_data.row_data` matches in the raw counts and exempts that column from the LSMDEMO gate.
