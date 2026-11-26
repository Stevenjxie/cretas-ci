-- Existing photography reviews remain readable with a NULL label-check snapshot.
ALTER TABLE label_qc_tasks ADD COLUMN label_checks_snapshot TEXT;
