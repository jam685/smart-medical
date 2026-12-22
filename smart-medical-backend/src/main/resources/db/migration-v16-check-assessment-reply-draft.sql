-- ============================================================================
-- migration-v16-check-assessment-reply-draft.sql
-- 医生编辑中的患者回复草稿持久化
--   reply_draft_text NULL     = 医生未编辑过，使用评估结果里的模型草稿
--   reply_draft_text 空字符串 = 医生明确清空
--   评估结果 result_json 中的模型草稿保持不变，便于审计对比
-- ============================================================================
ALTER TABLE sm_check_assessment
  ADD COLUMN reply_draft_text TEXT NULL COMMENT '医生编辑中的患者回复草稿（NULL=未编辑）' AFTER context_signature,
  ADD COLUMN reply_draft_updated_at TIMESTAMP NULL COMMENT '回复草稿最后保存时间' AFTER reply_draft_text;
