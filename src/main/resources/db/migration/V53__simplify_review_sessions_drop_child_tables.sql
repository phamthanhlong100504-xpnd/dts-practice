-- ============================================================================
-- V53: Simplify Critical & Wrong Review sessions to single-table models
-- Drop 4 child tables (_session_questions and _answers) and store snapshot/answers
-- directly as JSONB columns on the two session tables.
-- ============================================================================

-- 1. Critical question sessions: store initial learned IDs and answers inline
ALTER TABLE critical_question_sessions
    ADD COLUMN IF NOT EXISTS initial_learned_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS answers JSONB NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE critical_question_sessions
    DROP CONSTRAINT IF EXISTS ck_critical_session_initial_learned_ids,
    ADD CONSTRAINT ck_critical_session_initial_learned_ids
        CHECK (jsonb_typeof(initial_learned_ids) = 'array'),
    DROP CONSTRAINT IF EXISTS ck_critical_session_answers_json,
    ADD CONSTRAINT ck_critical_session_answers_json
        CHECK (jsonb_typeof(answers) = 'object');

UPDATE critical_question_sessions s
SET initial_learned_ids = COALESCE(
        (SELECT jsonb_agg(q.question_id ORDER BY q.question_order)
         FROM critical_question_session_questions q
         WHERE q.session_id = s.id AND q.initial_learned = TRUE),
        '[]'::jsonb
    ),
    answers = COALESCE(
        (SELECT jsonb_object_agg(
                    a.question_id::text,
                    jsonb_build_object(
                        'selectedAnswer', a.selected_answer,
                        'isCorrect', a.is_correct,
                        'answeredAt', a.answered_at
                    )
                )
         FROM critical_question_session_answers a
         WHERE a.session_id = s.id),
        '{}'::jsonb
    );

-- 2. Wrong question review sessions: store question_ids and answers inline
ALTER TABLE wrong_question_review_sessions
    ADD COLUMN IF NOT EXISTS question_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS answers JSONB NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE wrong_question_review_sessions
    DROP CONSTRAINT IF EXISTS ck_wrong_review_question_ids_json,
    ADD CONSTRAINT ck_wrong_review_question_ids_json
        CHECK (jsonb_typeof(question_ids) = 'array'),
    DROP CONSTRAINT IF EXISTS ck_wrong_review_answers_json,
    ADD CONSTRAINT ck_wrong_review_answers_json
        CHECK (jsonb_typeof(answers) = 'object');

UPDATE wrong_question_review_sessions s
SET question_ids = COALESCE(
        (SELECT jsonb_agg(q.question_id ORDER BY q.question_order)
         FROM wrong_question_review_session_questions q
         WHERE q.session_id = s.id),
        '[]'::jsonb
    ),
    answers = COALESCE(
        (SELECT jsonb_object_agg(
                    a.question_id::text,
                    jsonb_build_object(
                        'selectedAnswer', a.selected_answer,
                        'isCorrect', a.is_correct,
                        'answeredAt', a.answered_at
                    )
                )
         FROM wrong_question_review_answers a
         WHERE a.session_id = s.id),
        '{}'::jsonb
    );

-- 3. Drop the 4 redundant child tables
DROP TABLE IF EXISTS critical_question_session_answers CASCADE;
DROP TABLE IF EXISTS critical_question_session_questions CASCADE;
DROP TABLE IF EXISTS wrong_question_review_answers CASCADE;
DROP TABLE IF EXISTS wrong_question_review_session_questions CASCADE;
