-- =========================================================================
-- Migration: optimize-reporting-indexes.sql
-- Description: Bổ sung chỉ mục ngoại khóa cho các bảng báo cáo khảo sát
--              (answers, answer_options, options, questions, pages)
--              nhằm tăng tốc độ đọc trang Tổng quan và Phân tích câu hỏi
-- =========================================================================

-- 1. Chỉ mục cho bảng answers (chống Seq Scan khi đếm/lấy đáp án theo câu hỏi và bài nộp)
CREATE INDEX IF NOT EXISTS idx_answers_question_id ON answers(question_id);
CREATE INDEX IF NOT EXISTS idx_answers_response_id ON answers(response_id);

-- 2. Chỉ mục cho bảng answer_options (tăng tốc độ đếm trắc nghiệm Single/Multiple Choice)
CREATE INDEX IF NOT EXISTS idx_answer_options_option_id ON answer_options(option_id);
CREATE INDEX IF NOT EXISTS idx_answer_options_answer_id ON answer_options(answer_id);

-- 3. Chỉ mục cho bảng options (tăng tốc độ tải danh sách phương án câu hỏi)
CREATE INDEX IF NOT EXISTS idx_options_question_id ON options(question_id);

-- 4. Chỉ mục cho cấu trúc phân trang khảo sát
CREATE INDEX IF NOT EXISTS idx_questions_page_id ON questions(page_id);
CREATE INDEX IF NOT EXISTS idx_pages_survey_id ON pages(survey_id);

-- 5. Cập nhật thống kê bộ lập lịch truy vấn (Query Planner) của PostgreSQL
ANALYZE answers;
ANALYZE answer_options;
ANALYZE options;
ANALYZE questions;
ANALYZE pages;
ANALYZE responses;

