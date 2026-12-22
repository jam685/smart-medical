-- ============================================================
-- V8：AI 会话快照表（方案 B）
--
-- 背景：原架构 Redis 为主存储 + MySQL sm_pre_consult 为副本，属跨存储双写，
--       写入失败 / Redis 降级时两边会各自持有对方没有的数据（已实测复现）。
--
-- 本表把 MedicalGraphState 全量快照落到 MySQL，作为**唯一事实源**；
-- Redis 降级为纯读缓存（Cache-Aside），缓存丢失可从本表重建。
-- ============================================================

CREATE TABLE IF NOT EXISTS sm_ai_session (
    session_id        VARCHAR(64)  NOT NULL               COMMENT '会话 ID（ai_ / cs_ / ds_ 前缀）',
    patient_id        BIGINT       NULL                   COMMENT '患者 ID（患者会话）',
    doctor_id         BIGINT       NULL                   COMMENT '医生 ID（医生会话）',
    role              VARCHAR(16)  NOT NULL               COMMENT '会话归属角色 PATIENT / DOCTOR',
    current_stage     VARCHAR(32)  NOT NULL               COMMENT '当前阶段 PRE_CONSULT / DOCTOR_RECEIVE / FINISHED',
    assistant_session TINYINT(1)   NOT NULL DEFAULT 0     COMMENT '是否数字医生小林会话（不进预问诊历史列表）',
    state_json        JSON         NOT NULL               COMMENT 'MedicalGraphState 全量快照',
    last_content      VARCHAR(200) NULL                   COMMENT '最后一条消息摘要（列表页免解析 JSON）',
    last_time         DATETIME(3)  NULL                   COMMENT '最后一条消息时间',
    version           INT          NOT NULL DEFAULT 0     COMMENT '写入版本号（每次覆盖 +1，便于对账）',
    created_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (session_id),
    KEY idx_patient_time (patient_id, assistant_session, last_time),
    KEY idx_doctor_time  (doctor_id, last_time)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = 'AI 会话状态快照（唯一事实源）';
