-- PostgreSQL. Run separately with an authorized read-only account on a snapshot.
-- One row per nonblank product note, including retired / soft-deleted rows.
-- Counts are per factory. No text, excerpts or hashes leave the database.
-- This is a candidate list only. An authorized process owner must classify
-- the original notes in place before any separately approved migration.
BEGIN TRANSACTION READ ONLY;
SELECT factory_id,
       id AS product_type_id,
       deleted_at IS NOT NULL AS soft_deleted,
       char_length(notes) AS note_characters,
       count(*) OVER (PARTITION BY factory_id) AS factory_note_count
FROM product_types
WHERE notes IS NOT NULL AND notes ~ '[^[:space:]]'
ORDER BY factory_id, id;
ROLLBACK;
