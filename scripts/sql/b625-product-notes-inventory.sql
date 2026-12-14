-- Snapshot dry run: psql -X -v factory_id=TEST -f scripts/sql/b625-product-notes-inventory.sql
-- Missing or whitespace-only factory_id must fail before reading any products.
\set ON_ERROR_STOP on
\if :{?factory_id}
\else
  \set factory_id ''
\endif
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT :'factory_id' ~ '[^[:space:]]' AS valid_factory \gset
\if :valid_factory
\else
  DO $$ BEGIN RAISE EXCEPTION 'factory_id is required'; END $$;
\endif

-- Include retired and soft-deleted rows. Even an empty factory gets a comparison.
SELECT :'factory_id' AS factory_id, count(*) AS factory_total_count,
       count(*) FILTER (WHERE notes ~ '[^[:space:]]') AS factory_note_count
FROM public.product_types
WHERE factory_id = :'factory_id';

-- Candidates only. Classify in place before any separately approved migration.
SELECT factory_id, id AS product_type_id, deleted_at IS NOT NULL AS soft_deleted,
       char_length(notes) AS note_characters,
       count(*) OVER (PARTITION BY factory_id) AS factory_note_count
FROM public.product_types
WHERE factory_id = :'factory_id' AND notes ~ '[^[:space:]]'
ORDER BY factory_id, id;
ROLLBACK;
