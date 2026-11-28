# LSMDEMO P2R5

Run from the repository root using the existing private P2 evidence directory and the local ignored `.env.test`. All generated evidence, backups and label samples stay under the private directory.

```text
python -B scripts/demo-data/lsmdemo/p2r5/repair.py --work <P2-evidence-directory> --env <local-.env.test> --stage inspect
```

Run the stages in order. Each stage uses the same P2 tenant login, so authentication failures stop the run before a business mutation.

| Stage | Preview and apply |
| --- | --- |
| `inspect` | Read PostgreSQL schema and text markers, attendance classifications, recall links and page APIs. |
| `names` | Export the old text, candidate changes and table/column counts. Run the same stage with `--apply LSMDEMO-P2R5` to write the backed-up plan. The transaction checks exact old values, protects all other row fields and compares other tenants' counts inside its snapshot. Database timestamp triggers remain active. |
| `labels` | Select four existing LSMDEMO label batches. Run the same stage with `--apply LSMDEMO-P2R5` to register marked synthetic samples through the product endpoints. Move their exact tasks into manual review with scoped SQL because product submission dispatches AI analysis. Complete two through the review endpoint and exclude them from training. The AI screening count remains zero. This stage uses Pillow and the Windows Microsoft YaHei font. |
| `material-cache` | Read the active material list. After the display repair, `--apply LSMDEMO-P2R5` refreshes the exact LSMDEMO Redis list key when the API still shows old names. |
| `final` | With `--apply LSMDEMO-P2R5`, trigger one production ETL job and wait for it to finish. Without the flag, repeat only the readback, including the fact counts, page APIs, tenant comparisons and side-effect audits. |

Before retrying after an interrupted write, reconcile the exact ID or SQL old/new values and review the saved intent. The audit reports independent tenant-count changes separately. The final readback includes SmartBI capability and dashboard results even when those two product paths are unavailable.
