-- ============================================================================
-- migration-v15-check-assessment-signature.sql
-- 评估快照保存输入上下文签名，用于判断“最新评估是否已经过期”
-- 签名规则（见 CheckAssessmentSignature）：最后一条患者消息 ID + 已 SIGNED 报告 ID 集合
-- 说明：签发申请单、确认诊断、开处方不改变该签名；新患者消息或新签确认报告会改变。
-- ============================================================================
ALTER TABLE sm_check_assessment
  ADD COLUMN context_signature VARCHAR(64) NULL
    COMMENT '评估输入上下文签名（患者消息 + 已确认解读报告）' AFTER result_json;
