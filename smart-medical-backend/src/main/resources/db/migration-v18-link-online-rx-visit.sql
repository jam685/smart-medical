-- ============================================================================
-- migration-v18-link-online-rx-visit.sql
-- 在线问诊处方与当前就诊打通，避免两个开方入口重复开方：
--   在线问诊开方时优先关联该患者-医生当前 IN_PROGRESS/FINISHED 的就诊记录，
--   使「接诊管理」按 visit_id 查询能查到这张处方并只读展示。
--   同时回填历史已存在的在线问诊处方（visit_id IS NULL 且能匹配到当时就诊）。
-- ============================================================================

UPDATE sm_prescription p
JOIN sm_online_consult_record c ON c.id = p.consult_id
JOIN sm_visit v ON v.id = (
    SELECT v2.id
    FROM sm_visit v2
    WHERE v2.patient_id = c.patient_id
      AND v2.doctor_id = c.doctor_id
      AND v2.status IN ('IN_PROGRESS', 'FINISHED')
      AND v2.created_at <= p.created_at
    ORDER BY v2.created_at DESC, v2.id DESC
    LIMIT 1
)
SET p.visit_id = v.id,
    p.appointment_id = v.appointment_id
WHERE p.visit_id IS NULL
  AND p.consult_id IS NOT NULL;
