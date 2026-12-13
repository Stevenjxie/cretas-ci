-- Retain only review metadata after deletion or expiry. No candidate FK.
CREATE TABLE IF NOT EXISTS smart_bi_student_reviews (
    factory_id text NOT NULL,
    sample_id uuid NOT NULL,
    reviewed_by text NOT NULL CHECK (btrim(reviewed_by) <> ''),
    reason text NOT NULL CHECK (reason IN ('approved', 'name', 'uncertain', 'other')),
    reviewed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (factory_id, sample_id, reason)
);
ALTER TABLE smart_bi_student_reviews ENABLE ROW LEVEL SECURITY;
ALTER TABLE smart_bi_student_reviews FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS student_review_owner ON smart_bi_student_reviews;
CREATE POLICY student_review_owner ON smart_bi_student_reviews
    USING (factory_id = current_setting('app.factory_id', true))
    WITH CHECK (factory_id = current_setting('app.factory_id', true));
GRANT SELECT, INSERT ON smart_bi_student_reviews TO smartbi_user;
