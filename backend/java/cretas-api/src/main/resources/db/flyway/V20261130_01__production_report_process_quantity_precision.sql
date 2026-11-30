-- Keep the existing two-place behavior for other writers, including older application builds.
-- Numeric typmods coerce before BEFORE triggers, so use numeric and round exactly once here.
ALTER TABLE production_reports
    ADD COLUMN clerk_quantity_precision BOOLEAN NOT NULL DEFAULT FALSE,
    ALTER COLUMN input_quantity TYPE NUMERIC,
    ALTER COLUMN output_quantity TYPE NUMERIC,
    ADD CONSTRAINT production_reports_quantity_integer_bounds CHECK (
        abs(input_quantity) < 10000000000 AND abs(output_quantity) < 10000000000
    );

CREATE FUNCTION normalize_production_report_quantities() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    quantity_scale INTEGER := CASE WHEN NEW.clerk_quantity_precision THEN 6 ELSE 2 END;
BEGIN
    NEW.input_quantity := round(NEW.input_quantity, quantity_scale);
    NEW.output_quantity := round(NEW.output_quantity, quantity_scale);
    RETURN NEW;
END;
$$;

CREATE TRIGGER production_reports_normalize_quantities
    BEFORE INSERT OR UPDATE OF input_quantity, output_quantity, clerk_quantity_precision ON production_reports
    FOR EACH ROW EXECUTE FUNCTION normalize_production_report_quantities();
