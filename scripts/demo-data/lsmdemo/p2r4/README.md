# LSMDEMO P2R4 data finish

Run from the repository root. The runner requires the existing private P2/P2R3 evidence directory and the local ignored `.env.test`. The hash and ID checkpoints live under the directory passed to `--work`, in `p2r4/`.

```text
python scripts/demo-data/lsmdemo/p2r4/run.py --work <private-work-directory> --env <local-.env.test> --stage inspect
```

Each stage defaults to preview or readback. Run the same command with `--apply LSMDEMO-P2R4` for the applicable stage, using this order.

| Stage | Scope |
| --- | --- |
| `attendance` | Reuse the scoped shift assignment if present. Use the demo day shift otherwise. Populate Monday through Friday, and retain any existing punches. Record missing clock-outs with the supported `OTHER` exception type. |
| `products` | Remove the prefix via the product API, with an exact-ID readback, historical name snapshot digests and the three canceled plan IDs from the P2R3 receipt. The product API can normalize an empty semi-finished specification to an empty string. |
| `recalls` | Close the two signed P2R3 shipments with a second authenticated finance user. Confirm adjustment, quarantined return stock and disposal against the original shipment and stock. Preserve the trace warning for possible, unconfirmed transfers. |
| `recall-accounting` | Post the two new return vouchers. Set each demo recall's initiation and freeze timestamps to the signed source shipment's timestamp. Preserve the execution-time closing, financial and audit records. |
| `cost` | Use the SKU process API for per-batch active labor minutes. Add factory monthly overhead profiles as master data. Verify posted vouchers, historical batch costs and actual cost summary while applying the configuration. |
| `final` | Trigger one tenant ETL and read back the three facts and aggregates. Check the tenant counts and the operation, notification and LLM audits. |

The API ledger records intent before send. Reconcile an unacknowledged mutation against the live exact ID before replaying it. Trace and recall UI readback uses the canonical production-readonly CLI in a fresh guarded browser session.

```text
node --env-file=<local-.env.test> scripts/demo-data/lsmdemo/p2r4/pages.cjs <private-work-directory>/p2r4
```
