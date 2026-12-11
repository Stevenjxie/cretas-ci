CREATE SCHEMA stage_catalog_audit;
CREATE TABLE stage_catalog_audit.changes (
    event_id bigint GENERATED ALWAYS AS IDENTITY,
    statement text NOT NULL,
    intent_code text NOT NULL,
    activated boolean NOT NULL,
    vector_added boolean NOT NULL
);

CREATE FUNCTION stage_catalog_audit.record_change() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
    was_active boolean := false;
    had_vector boolean := false;
BEGIN
    IF NEW.factory_id IS NOT NULL OR NEW.is_active IS NOT TRUE OR NEW.deleted_at IS NOT NULL THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.intent_code = NEW.intent_code THEN
        was_active := OLD.factory_id IS NULL AND OLD.is_active IS TRUE AND OLD.deleted_at IS NULL;
        had_vector := was_active AND OLD.embedding IS NOT NULL;
    END IF;
    IF NOT was_active OR (NOT had_vector AND NEW.embedding IS NOT NULL) THEN
        INSERT INTO stage_catalog_audit.changes (statement, intent_code, activated, vector_added)
        VALUES (current_query(), NEW.intent_code, NOT was_active, NOT had_vector AND NEW.embedding IS NOT NULL);
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER stage_catalog_migration_audit
AFTER INSERT OR UPDATE ON public.ai_intent_configs
FOR EACH ROW EXECUTE FUNCTION stage_catalog_audit.record_change();

-- Row-level audit for examples, phrases and lexicon: records the natural key of every row
-- inserted (or re-keyed) after seeding, with the statement that did it, so verify can
-- attribute stage-only rows to a migration file newer than the snapshot.
CREATE TABLE stage_catalog_audit.row_changes (
    event_id bigint GENERATED ALWAYS AS IDENTITY,
    kind text NOT NULL,
    key text[] NOT NULL,
    statement text NOT NULL
);

CREATE FUNCTION stage_catalog_audit.record_row() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
    new_key text[];
    old_key text[];
    row_kind text;
BEGIN
    IF TG_TABLE_NAME = 'ai_intent_examples' THEN
        row_kind := 'examples';
        new_key := ARRAY[NEW.intent_code, NEW.example_text];
        IF TG_OP = 'UPDATE' THEN old_key := ARRAY[OLD.intent_code, OLD.example_text]; END IF;
    ELSIF TG_TABLE_NAME = 'ai_intent_phrase_registry' THEN
        row_kind := 'phrases';
        new_key := ARRAY[NEW.factory_id, NEW.business_type, NEW.normalized_text];
        IF TG_OP = 'UPDATE' THEN old_key := ARRAY[OLD.factory_id, OLD.business_type, OLD.normalized_text]; END IF;
    ELSE
        row_kind := 'lexicon';
        new_key := ARRAY[NEW.factory_id, NEW.entity_type, NEW.alias];
        IF TG_OP = 'UPDATE' THEN old_key := ARRAY[OLD.factory_id, OLD.entity_type, OLD.alias]; END IF;
    END IF;
    IF TG_OP = 'INSERT' OR old_key IS DISTINCT FROM new_key THEN
        INSERT INTO stage_catalog_audit.row_changes (kind, key, statement)
        VALUES (row_kind, new_key, current_query());
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER stage_catalog_row_audit AFTER INSERT OR UPDATE ON public.ai_intent_examples
FOR EACH ROW EXECUTE FUNCTION stage_catalog_audit.record_row();
CREATE TRIGGER stage_catalog_row_audit AFTER INSERT OR UPDATE ON public.ai_intent_phrase_registry
FOR EACH ROW EXECUTE FUNCTION stage_catalog_audit.record_row();
CREATE TRIGGER stage_catalog_row_audit AFTER INSERT OR UPDATE ON public.ai_entity_lexicon
FOR EACH ROW EXECUTE FUNCTION stage_catalog_audit.record_row();
