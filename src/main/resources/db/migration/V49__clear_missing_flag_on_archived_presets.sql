-- Clear stale missing-question flags on already ARCHIVED preset exam sets
UPDATE preset_exam_sets
SET has_missing_questions = FALSE,
    updated_at = NOW()
WHERE status = 'ARCHIVED'
  AND has_missing_questions = TRUE;
