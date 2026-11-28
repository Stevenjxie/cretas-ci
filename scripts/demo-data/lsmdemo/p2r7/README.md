# LSMDEMO production work-process rename

Run `python -B scripts/demo-data/lsmdemo/p2r7/rename.py --work <private-P2-directory> --env <ignored-.env.test>` to verify the live production identity, both sandbox session states and the 18 reviewed process IDs. The private directory must contain the original P2 receipt and master sample. Add `--confirm LSMDEMO-DATA-1128-P2R7-R2` for the production write.

The script saves the original names and read-only tenant controls. Seven rows use the product PUT request with the replacement name and existing category. The API rejects the 11 legacy rows whose existing yield bounds are equal. For that cohort the script tests a guarded transaction with rollback, confirms that the backup still matches, and changes only the names and optimistic-lock versions. The SQL requires the original ID, tenant, name, version, and fingerprint. Every acknowledged ID is recorded locally.

The database comparison includes all other tenants' work-process counts and row fingerprints. The runner reads every production-batch page, scans both databases, submits one LSMDEMO SmartBI ETL, reads back its facts, repeats the marker scan, and records the notification and LLM audits. Keep the evidence and credentials outside Git.

If a write is interrupted after `write-intent.json` is created, reconcile the saved IDs with live records and check the ETL checkpoint in `p2-created-ids.json` before any replay. The sandbox only exposes idle-state and capability checks through this runner. The installed sandbox hooks have no supported procedure for replacing an existing slot's baseline.
