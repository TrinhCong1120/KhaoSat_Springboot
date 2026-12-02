-- =========================================================================
-- Migration: report-engine-v3-phase1.sql
-- Description: Composite covering indexes for EAV reporting & Feature Flags
-- =========================================================================

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_answers_question_response
ON answers (question_id, response_id)
INCLUDE (answer_number, answer_text, answer_date);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_answer_options_option_answer
ON answer_options (option_id, answer_id);

CREATE TABLE IF NOT EXISTS report_feature_flags (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    flag_key VARCHAR(100) NOT NULL,
    survey_id UUID NULL,
    user_id UUID NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (flag_key, survey_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_report_feature_flags_lookup
ON report_feature_flags (flag_key, survey_id, user_id);

