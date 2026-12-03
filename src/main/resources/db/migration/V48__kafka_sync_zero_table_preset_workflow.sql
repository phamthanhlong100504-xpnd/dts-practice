-- ============================================================================
-- V48: Drop V39 empty compatibility views (0 new tables, 0 audit tables),
--      support custom chapters & per-question version chains in questions,
--      and widen flexible preset question/duration bounds on preset_exam_sets.
-- ============================================================================

-- 1. Remove the 5 empty V39 WHERE false views that blocked admin preset mutations
DROP VIEW IF EXISTS admin_preset_drafts CASCADE;
DROP VIEW IF EXISTS admin_preset_draft_questions CASCADE;
DROP VIEW IF EXISTS admin_preset_draft_audit CASCADE;
DROP VIEW IF EXISTS admin_preset_reviews CASCADE;
DROP VIEW IF EXISTS admin_preset_release_audit CASCADE;

-- 2. Extend existing questions table for Kafka chapter/version sync (0 new tables)
ALTER TABLE questions DROP CONSTRAINT IF EXISTS questions_chapter_check;
ALTER TABLE questions ADD CONSTRAINT questions_chapter_check CHECK (chapter >= 0);

ALTER TABLE questions DROP CONSTRAINT IF EXISTS uq_questions_bank_source;
DROP INDEX IF EXISTS uq_questions_bank_source;
CREATE UNIQUE INDEX IF NOT EXISTS uq_questions_bank_source_active
    ON questions (bank_version, source_question_id)
    WHERE is_active = TRUE AND source_question_id IS NOT NULL;

ALTER TABLE questions
    ADD COLUMN IF NOT EXISTS content_builder_chapter_id UUID NULL,
    ADD COLUMN IF NOT EXISTS chapter_title VARCHAR(255) NULL,
    ADD COLUMN IF NOT EXISTS question_version INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS replaced_by_question_id INTEGER NULL REFERENCES questions(id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_questions_cb_chapter_active
    ON questions (content_builder_chapter_id, is_active)
    WHERE content_builder_chapter_id IS NOT NULL;

-- 3. Widen preset_exam_sets bounds for flexible per-chapter random authoring
ALTER TABLE preset_exam_sets DROP CONSTRAINT IF EXISTS chk_preset_exam_sets_counts;
ALTER TABLE preset_exam_sets
    ADD CONSTRAINT chk_preset_exam_sets_counts CHECK (
        total_questions BETWEEN 1 AND 200
        AND duration_minutes BETWEEN 1 AND 300
        AND display_order > 0
    );

-- Ensure PUBLISHED presets remain immutable on content/structure but allow archiving & warning flags
CREATE OR REPLACE FUNCTION adm04_protect_published_preset()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' AND OLD.status = 'PUBLISHED' THEN
        RAISE EXCEPTION 'Published preset cannot be deleted; archive it instead' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'PUBLISHED' AND (
        NEW.code IS DISTINCT FROM OLD.code OR
        NEW.title IS DISTINCT FROM OLD.title OR
        NEW.license_class IS DISTINCT FROM OLD.license_class OR
        NEW.bank_version IS DISTINCT FROM OLD.bank_version OR
        NEW.total_questions IS DISTINCT FROM OLD.total_questions OR
        NEW.duration_minutes IS DISTINCT FROM OLD.duration_minutes OR
        NEW.logical_set_id IS DISTINCT FROM OLD.logical_set_id OR
        NEW.version_number IS DISTINCT FROM OLD.version_number
    ) THEN
        RAISE EXCEPTION 'Published preset is immutable; create a new version' USING ERRCODE = '23514';
    END IF;
    RETURN COALESCE(NEW, OLD);
END;
$$ LANGUAGE plpgsql;
