-- ============================================================
-- V9：AI 对话幂等键
--
-- 目的：网络抖动 / 前端重试 / 用户连点 导致同一轮消息被重复写入时，
--       由数据库唯一索引兜底拦截（第二道防线；第一道是 Redis 幂等缓存）。
--
-- 设计要点：
--   1) request_id 由客户端生成（UUID），重试时必须复用同一个值；
--   2) 唯一键包含 sender —— 同一轮会写 PATIENT + AI 两行，两者不冲突；
--   3) 存量数据 request_id 为 NULL，MySQL 唯一索引允许多个 NULL，不影响历史数据。
--
-- 注意：不能用 content 做幂等键 —— 实测数据表明患者会真实地重复说同一句话
--       （间隔 1~2 分钟），按内容去重会吞掉合法消息。
-- ============================================================

ALTER TABLE sm_pre_consult
    ADD COLUMN request_id VARCHAR(64) NULL COMMENT '客户端幂等键（前端每次发送生成的 UUID，重试复用）' AFTER session_id;

ALTER TABLE sm_pre_consult
    ADD UNIQUE KEY uk_session_request_sender (session_id, request_id, sender);
