-- ============================================================================
-- V47: Preserve historical theory exam answers via question_snapshot JSONB,
--      support active/soft-deleted questions for Content Builder HTTP sync,
--      and allow controlled question replacement on affected published presets.
-- ============================================================================

-- 1. Snapshot theory exam answers so historical reviews stay intact when questions change or deactivate
ALTER TABLE exam_answers
    ADD COLUMN IF NOT EXISTS question_snapshot JSONB NULL;

UPDATE exam_answers ea
SET question_snapshot = jsonb_build_object(
    'id', q.id,
    'sourceQuestionId', q.source_question_id,
    'chapter', q.chapter,
    'questionText', q.question_text,
    'options', q.options,
    'correctAnswer', q.correct_answer,
    'isCritical', q.is_critical,
    'explanation', q.explanation,
    'imageUrl', q.image_url,
    'mediaFileId', q.media_file_id,
    'bankVersion', q.bank_version
)
FROM questions q
WHERE ea.question_id = q.id
  AND ea.question_snapshot IS NULL;

-- 2. Track active vs removed/hidden questions from Content Builder
ALTER TABLE questions
    ADD COLUMN IF NOT EXISTS is_active BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ NULL;

CREATE INDEX IF NOT EXISTS idx_questions_bank_active
    ON questions (bank_version, is_active, chapter);

-- 3. Track fixed preset sets that lost an inactive/deleted question and permit controlled replacement
ALTER TABLE preset_exam_sets
    ADD COLUMN IF NOT EXISTS has_missing_questions BOOLEAN NOT NULL DEFAULT FALSE;

CREATE OR REPLACE FUNCTION adm04_protect_published_preset()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = 'PUBLISHED' AND (
        NEW.code IS DISTINCT FROM OLD.code OR
        NEW.title IS DISTINCT FROM OLD.title OR
        NEW.license_class IS DISTINCT FROM OLD.license_class OR
        NEW.bank_version IS DISTINCT FROM OLD.bank_version OR
        NEW.total_questions IS DISTINCT FROM OLD.total_questions OR
        NEW.duration_minutes IS DISTINCT FROM OLD.duration_minutes OR
        NEW.logical_set_id IS DISTINCT FROM OLD.logical_set_id OR
        NEW.version_number IS DISTINCT FROM OLD.version_number
    ) THEN
        RAISE EXCEPTION 'Published preset is immutable; create a new reviewed version' USING ERRCODE = '23514';
    END IF;
    RETURN COALESCE(NEW, OLD);
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION adm04_protect_published_preset_questions()
RETURNS TRIGGER AS $$
DECLARE old_id UUID;
BEGIN
    IF current_setting('dts.allow_preset_question_replace', true) = 'true' THEN
        RETURN COALESCE(NEW, OLD);
    END IF;
    old_id := CASE WHEN TG_OP = 'INSERT' THEN NEW.preset_exam_set_id ELSE OLD.preset_exam_set_id END;
    IF EXISTS(SELECT 1 FROM preset_exam_sets WHERE id = old_id AND status = 'PUBLISHED') THEN
        RAISE EXCEPTION 'Published preset questions are immutable' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.preset_exam_set_id IS DISTINCT FROM OLD.preset_exam_set_id THEN
        RAISE EXCEPTION 'Cannot move preset questions between sets' USING ERRCODE = '23514';
    END IF;
    RETURN COALESCE(NEW, OLD);
END;
$$ LANGUAGE plpgsql;
