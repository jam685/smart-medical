-- ============================================================================
-- migration-v11-check-order-item.sql
-- 检查申请单按项目跟踪 + 报告可多次上传
-- 设计要点：
--   1) sm_check_order_item 记录申请单内每个检查项目的状态（PENDING/REPORTED）；
--   2) sm_report 增加 check_order_item_id，报告挂到具体检查项目；
--   3) 回填已有申请单项目（item_ids JSON 展开），历史 DONE 单的项目标记为 REPORTED；
--   4) 旧报告在“申请单只有一个项目”时可自动关联到该项目，多项目旧单保持为空。
-- ============================================================================

-- 1) 申请单项目明细
CREATE TABLE IF NOT EXISTS sm_check_order_item (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_id    BIGINT       NOT NULL COMMENT '所属检查申请单',
  item_id     BIGINT       NOT NULL COMMENT '检查项目 ID（sm_check_item.id）',
  item_name   VARCHAR(50)  NOT NULL COMMENT '项目名称快照',
  category    VARCHAR(20)  NULL COMMENT '类别快照',
  exec_room   VARCHAR(50)  NULL COMMENT '执行科室快照',
  price       DECIMAL(8,2) NULL COMMENT '价格快照',
  status      VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING=待上传报告 / REPORTED=已上传报告',
  created_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  updated_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_order_item_order (order_id),
  KEY idx_order_item_item (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检查申请单项目明细';

-- 2) 报告关联到申请单项目
ALTER TABLE sm_report
  ADD COLUMN check_order_item_id BIGINT NULL COMMENT '关联申请单项目明细' AFTER check_order_id,
  ADD KEY idx_report_order_item (check_order_item_id);

-- 3) 回填历史申请单项目（从 item_ids JSON 展开）
INSERT INTO sm_check_order_item (order_id, item_id, item_name, price, status, created_at, updated_at)
SELECT o.id,
       jt.item_id,
       jt.item_name,
       COALESCE(jt.price, 0),
       CASE WHEN o.status = 'DONE' THEN 'REPORTED' ELSE 'PENDING' END,
       COALESCE(o.created_at, NOW()),
       COALESCE(o.created_at, NOW())
FROM sm_check_order o
JOIN JSON_TABLE(o.item_ids, '$[*]' COLUMNS (
       item_id   BIGINT       PATH '$.itemId',
       item_name VARCHAR(100) PATH '$.itemName',
       price     DECIMAL(8,2) PATH '$.price'
     )) jt ON TRUE
WHERE jt.item_id IS NOT NULL
  AND jt.item_name IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM sm_check_order_item i WHERE i.order_id = o.id);

-- 4) 旧申请单只有一个项目时，把已有报告关联到该项目
UPDATE sm_report r
JOIN sm_check_order o ON o.id = r.check_order_id
JOIN sm_check_order_item i ON i.order_id = o.id
SET r.check_order_item_id = i.id
WHERE r.check_order_item_id IS NULL
  AND (SELECT COUNT(*) FROM sm_check_order_item x WHERE x.order_id = o.id) = 1;
