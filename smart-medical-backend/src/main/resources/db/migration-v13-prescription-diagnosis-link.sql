-- ============================================================================
-- migration-v13-prescription-diagnosis-link.sql
-- 处方关联医生确认诊断记录，便于追溯“确认诊断 → 处方”的依据链
-- ============================================================================
ALTER TABLE sm_prescription
  ADD COLUMN diagnosis_confirmation_id BIGINT NULL COMMENT '关联医生确认诊断记录（sm_diagnosis_confirmation.id）' AFTER visit_id,
  ADD KEY idx_prescription_diagnosis_confirmation (diagnosis_confirmation_id);
