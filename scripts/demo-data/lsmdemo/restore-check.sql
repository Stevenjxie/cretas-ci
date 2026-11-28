\set ON_ERROR_STOP on
SET LOCAL statement_timeout = '90s';
SET LOCAL lock_timeout = '2s';
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL client_min_messages = notice;

DO $verify$
DECLARE
    t record;
    difference bigint;
    restored_count bigint;
    checked_rows bigint := 0;
BEGIN
    IF EXISTS (
        SELECT * FROM lsmdemo_rebuild_20261127_original._snapshot_manifest
        EXCEPT ALL SELECT * FROM lsmdemo_rebuild_20261127._snapshot_manifest
    ) OR EXISTS (
        SELECT * FROM lsmdemo_rebuild_20261127._snapshot_manifest
        EXCEPT ALL SELECT * FROM lsmdemo_rebuild_20261127_original._snapshot_manifest
    ) THEN
        RAISE EXCEPTION 'Archive manifest differs';
    END IF;

    FOR t IN SELECT * FROM lsmdemo_rebuild_20261127_original._snapshot_manifest ORDER BY source_table LOOP
        EXECUTE format($compare$
            WITH original AS (SELECT t::text AS row_value FROM lsmdemo_rebuild_20261127_original.%1$I t),
                 replayed AS (SELECT t::text AS row_value FROM lsmdemo_rebuild_20261127.%1$I t)
            SELECT (SELECT count(*) FROM replayed),
                   (SELECT count(*) FROM (TABLE original EXCEPT ALL TABLE replayed) d)
                   + (SELECT count(*) FROM (TABLE replayed EXCEPT ALL TABLE original) d)
        $compare$, t.source_table) INTO restored_count, difference;
        IF difference <> 0 OR restored_count <> t.rows THEN
            RAISE EXCEPTION 'Archive mismatch for %', t.source_table;
        END IF;
        checked_rows := checked_rows + restored_count;
    END LOOP;

    IF checked_rows = 0 THEN
        RAISE EXCEPTION 'Missing restore positive control';
    END IF;
END
$verify$;

SELECT format('RESTORE_VERIFIED db=%s tables=%s rows=%s differences=0',
              current_database(), count(*), sum(rows))
FROM lsmdemo_rebuild_20261127._snapshot_manifest;

ROLLBACK;
DO $verify$
BEGIN
    IF to_regnamespace('lsmdemo_rebuild_20261127') IS NULL
        OR to_regnamespace('lsmdemo_rebuild_20261127_original') IS NOT NULL THEN
        RAISE EXCEPTION 'Rollback did not restore the original schema name';
    END IF;
END
$verify$;
SELECT format('ROLLBACK_VERIFIED db=%s', current_database());
