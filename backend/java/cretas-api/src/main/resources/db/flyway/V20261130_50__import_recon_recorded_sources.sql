-- Opt-in only. Existing factories continue to use the workbook-to-workbook comparison.
CREATE TABLE import_recon_recorded_scope (
    factory_id varchar(50) PRIMARY KEY,
    enabled boolean NOT NULL DEFAULT false,
    date_from date NOT NULL,
    date_to date NOT NULL,
    day_source_name text NOT NULL CHECK (length(trim(day_source_name)) BETWEEN 1 AND 200),
    batch_source_name text NOT NULL CHECK (length(trim(batch_source_name)) BETWEEN 1 AND 200),
    day_upload_id bigint CHECK (day_upload_id > 0),
    day_upload_date_column text,
    day_upload_code_column text,
    day_upload_quantity_column text,
    CHECK (date_to - date_from BETWEEN 0 AND 365),
    CHECK (num_nonnulls(day_upload_id, day_upload_date_column, day_upload_code_column,
                        day_upload_quantity_column) IN (0, 4))
);

-- A non-null result identifies a recorded-source run. Each run retains its own batch evidence.
ALTER TABLE import_recon_runs
    ADD COLUMN recorded_differences jsonb,
    ADD COLUMN checked_batches integer NOT NULL DEFAULT 0;

CREATE INDEX import_recon_recorded_runs_factory_idx ON import_recon_runs (factory_id, id DESC)
    WHERE recorded_differences IS NOT NULL;
