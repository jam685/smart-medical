-- ============================================================================
-- migration-v14-prescription-consult.sql
-- 处方表增加 consult_id，支持在线问诊直接开方；与就诊 visit_id 二选一
-- ============================================================================
ALTER TABLE sm_prescription
  ADD COLUMN consult_id BIGINT NULL COMMENT '关联在线问诊记录（在线问诊开方）' AFTER visit_id,
  ADD KEY idx_prescription_consult (consult_id);
