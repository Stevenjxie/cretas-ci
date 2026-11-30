-- Data-preserving rollback: retain both ownership and approval columns and data.
-- Restoring an older Python version restores its pre-fix visibility and writes.
BEGIN;
SET LOCAL lock_timeout = '5s';
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                 WHERE table_schema = current_schema()
                   AND table_name = 'food_knowledge_documents'
                   AND column_name = 'factory_id') THEN
    RAISE EXCEPTION 'factory_id missing; stop and investigate';
  END IF;
END $$;
SELECT factory_id, public_approved, count(*)
FROM food_knowledge_documents GROUP BY factory_id, public_approved
ORDER BY factory_id NULLS FIRST, public_approved;
COMMIT;
