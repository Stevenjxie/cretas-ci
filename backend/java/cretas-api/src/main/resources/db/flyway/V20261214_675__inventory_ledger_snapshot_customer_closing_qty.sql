SET LOCAL lock_timeout = '3s';

ALTER TABLE inventory_ledger_snapshots
    ADD COLUMN customer_closing_qty NUMERIC(18,6);
