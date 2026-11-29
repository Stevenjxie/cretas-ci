-- NULL remains platform/public for existing documents; no ownership is inferred.
ALTER TABLE food_knowledge_documents ADD COLUMN IF NOT EXISTS factory_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_food_kb_document_factory_id ON food_knowledge_documents (factory_id);
