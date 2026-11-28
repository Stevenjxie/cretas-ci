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
