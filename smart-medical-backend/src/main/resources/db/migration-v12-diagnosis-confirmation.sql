-- ============================================================================
-- migration-v12-diagnosis-confirmation.sql
-- 医生确认诊断 + 处方门禁依据
-- 设计要点：
--   1) 每次医生确认诊断都以独立记录保存，关联评估快照（assessment_id）和问诊；
--   2) 同一评估只能确认一次；
--   3) 处方门禁以“同一患者-医生是否存在已确认诊断”为依据，且只对已进入
--      新检查评估流程的患者生效，避免破坏未走该流程的旧线下处方。
-- ============================================================================

CREATE TABLE IF NOT EXISTS sm_diagnosis_confirmation (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  consult_id     BIGINT       NOT NULL COMMENT '所属在线问诊记录',
  assessment_id  BIGINT       NOT NULL COMMENT '来源检查需求评估记录',
  patient_id     BIGINT       NOT NULL,
  doctor_id      BIGINT       NOT NULL,
  diagnosis      VARCHAR(500) NOT NULL COMMENT '医生确认的诊断',
  advice         VARCHAR(1000) NULL COMMENT '医生确认的处置建议',
  created_at     TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  updated_at     TIMESTAMP    DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_diagnosis_assessment (assessment_id),
  KEY idx_diagnosis_consult (consult_id),
  KEY idx_diagnosis_patient_doctor (patient_id, doctor_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='医生确认诊断记录';
