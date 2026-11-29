-- NULL indicates unassigned ownership; it does not establish publication approval.
ALTER TABLE food_knowledge_documents ADD COLUMN IF NOT EXISTS factory_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_food_kb_document_factory_id ON food_knowledge_documents (factory_id);
-- Existing NULL owners are unverified, not automatically approved for publication.
ALTER TABLE food_knowledge_documents ADD COLUMN IF NOT EXISTS public_approved BOOLEAN NOT NULL DEFAULT FALSE;
