-- migration-v23-appointment-payment.sql
-- 挂号在线支付（一期为模拟支付）：待支付挂号单 + 支付单；支付成功后才生成就诊记录。
SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS sm_payment_order (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
  order_no VARCHAR(40) NOT NULL COMMENT '支付单号',
  appointment_id BIGINT NOT NULL COMMENT '关联挂号单 sm_appointment.id',
  patient_id BIGINT NOT NULL COMMENT '患者 ID',
  amount INT NOT NULL COMMENT '支付金额（元，下单时快照）',
  status VARCHAR(20) NOT NULL DEFAULT 'UNPAID' COMMENT 'UNPAID待支付/PAID已支付/CLOSED已关闭/REFUNDED已退款',
  pay_method VARCHAR(20) DEFAULT 'MOCK' COMMENT '支付方式：MOCK模拟支付/TRANSFER改约转入',
  expired_at DATETIME NOT NULL COMMENT '支付截止时间',
  paid_at DATETIME DEFAULT NULL COMMENT '支付时间',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_payment_order_no (order_no),
  KEY idx_payment_appointment (appointment_id),
  KEY idx_payment_patient (patient_id),
  KEY idx_payment_status_expire (status, expired_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='挂号支付单';

SELECT COUNT(*) AS payment_table_ready FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sm_payment_order';
