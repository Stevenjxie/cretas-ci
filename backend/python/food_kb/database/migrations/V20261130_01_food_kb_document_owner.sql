-- Serialize old-version writes and concurrent migration attempts with backfill.
BEGIN;
SET LOCAL lock_timeout = '5s';
LOCK TABLE food_knowledge_documents IN ACCESS EXCLUSIVE MODE;
ALTER TABLE food_knowledge_documents ADD COLUMN IF NOT EXISTS factory_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_food_kb_document_factory_id ON food_knowledge_documents (factory_id);
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                 WHERE table_schema = current_schema()
                   AND table_name = 'food_knowledge_documents'
                   AND column_name = 'public_approved') THEN
    ALTER TABLE food_knowledge_documents ADD COLUMN public_approved BOOLEAN NOT NULL DEFAULT FALSE;
    UPDATE food_knowledge_documents SET public_approved = TRUE WHERE factory_id IS NULL;
  END IF;
END $$;
COMMIT;
