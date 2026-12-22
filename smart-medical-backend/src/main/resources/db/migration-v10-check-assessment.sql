-- ============================================================================
-- migration-v10-check-assessment.sql
-- 检查需求评估（assess）快照表 + 与检查申请单的关联
-- 设计要点：
--   1) 每次 assess 的完整结构化结果存入 result_json，供医生确认/审计追溯；
--   2) 医生确认评估建议后直接签发申请单，issued_order_id 记录对应申请单；
--   3) 后续按项目跟踪报告、多轮检查可在本表基础上扩展轮次字段，不改已有数据。
-- ============================================================================

CREATE TABLE IF NOT EXISTS sm_check_assessment (
  id                     BIGINT AUTO_INCREMENT PRIMARY KEY,
  consult_id             BIGINT       NOT NULL COMMENT '所属在线问诊记录',
  doctor_id              BIGINT       NOT NULL COMMENT '执行评估的接诊医生',
  stage                  VARCHAR(30)  NOT NULL COMMENT '评估阶段：ASK_MORE/RECOMMEND_TESTS/NO_TEST/AWAIT_REPORT/READY_DIAGNOSIS/URGENT/MANUAL_REVIEW',
  guideline_available    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否检索到达到阈值的临床指南片段',
  last_patient_message_id BIGINT      NULL COMMENT '本次评估时最后一条患者消息 ID（后续用于判断是否需要重新评估）',
  result_json            JSON         NOT NULL COMMENT 'CheckAssessmentResult 完整快照',
  issued_order_id        BIGINT       NULL COMMENT '医生确认后直接签发的检查申请单 ID',
  issued_at              TIMESTAMP    NULL COMMENT '医生确认签发时间',
  created_at             TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  KEY idx_assessment_consult (consult_id, id),
  KEY idx_assessment_issued_order (issued_order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检查需求评估快照';
