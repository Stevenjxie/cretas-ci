# LSMDEMO P2R6 display cleanup

Use the private P2 evidence directory as `--work` and the ignored local environment file as `--env`. Keep the backup and the evidence outside Git. Each stage uses the live LSMDEMO admin identity.

| Command | Evidence |
| --- | --- |
| `python -B scripts/demo-data/lsmdemo/p2r6/inspect_live.py --work <private-dir> --env <ignored-env>` | Collect the catalog-driven full scan of both databases and rerun the original `p2r6-fullscan.sql` from the private evidence directory. |
| `python -B scripts/demo-data/lsmdemo/p2r6/execute.py --work <private-dir> --env <ignored-env> --stage prepare` | Export `p2r6/display-backup.json`, compare tenant counts, and dry-run each database transaction with rollback. |
| Same command with `--stage probe` | Page through production batches and the traceability list. Record nonempty forward and backward trace controls from batches with matching legacy shipments. |
| Same command with `--stage gate` | Fail on any marker outside the explicit exemption list. The scan discovers all public base tables and views with `factory_id` and checks their `text`, `varchar` and `char` columns. Run it before and after the repair. |
| Same command with `--stage apply --confirm LSMDEMO-DATA-1128-P2R6` | Verify the catalog, current values, tenant counts and sandbox baseline evidence. Write each backed-up cohort in its own transaction, check protected fields and trigger the LSMDEMO production ETL once. |
| Same command with `--stage verify` | Repeat both scans and the live API readback, compare other tenants' counts, and record the ETL facts, notification audit and model-call audit. The API gate evaluates every returned string, including source process names. |
| `python -B scripts/demo-data/lsmdemo/p2r6/receipt.py --work <private-dir>` | Append `p2r6` to the existing P2 receipt after committing the scripts. |

Check the six-process evidence with the sandbox slot's `verify-baseline-1127.py` and write its JSON output to `p2r6/sandbox-baseline-verified.json` before `apply`. The manifest verifies the exported rows. The demo workflow sends the stored `processName` in the process report, and `ClerkProcessEntryServiceImpl` tries to resolve it by exact name. The production batch list fills `sourceProcessName` from the same work-process master and the UI displays it. The receipt records the SQL gate and the API gate independently.

SmartBI upload 5304 supplies the legacy sales rows. `product_id` participates in the distinct-product KPI and remains an identifier. Upload 5332 supplies the dynamic category column and its raw `row_data`; the patch changes the category column. Production batch, report and daily facts are refreshed through the production ETL endpoint.

The exact-row backups contain the before and after display values and a digest of the other row fields. Database timestamp triggers remain active. If a write is interrupted after `write-intent.json` exists, reconcile the current rows and the recorded ETL checkpoint before any retry. Preserve previously captured evidence.
