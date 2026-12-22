-- ============================================================================
-- migration-v8-check-flow.sql
-- 检查闭环流程：检查项目字典 + 检查申请单 + 报告解读 + 问诊阶段扩展
-- 设计要点：
--   1) sm_check_item：结构化字典（MySQL 单轨，不向量化），AI 检查建议时读表注入
--   2) sm_check_order：按申请单维度闭环；PENDING_CONFIRM=AI建议待医生签发
--   3) sm_report 扩展：关联问诊与申请单，支持多模态解读文本与解读状态
--   4) sm_online_consult_record 扩展 check_stage：驱动问诊阶段流转
-- ============================================================================

-- -------------------- 1. 检查项目字典 --------------------
CREATE TABLE IF NOT EXISTS sm_check_item (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  item_name       VARCHAR(50)  NOT NULL COMMENT '检查项目名',
  category        VARCHAR(20)  NOT NULL COMMENT '检验/影像/功能检查',
  exec_room       VARCHAR(50)  NOT NULL COMMENT '执行科室/检查室',
  scene           VARCHAR(500) NOT NULL COMMENT '适用场景（AI匹配依据）',
  reference_price DECIMAL(8,2) NOT NULL DEFAULT 0 COMMENT '参考价格（演示值）',
  status          VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/DISABLED',
  created_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_category (category)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检查项目字典';

-- -------------------- 2. 检查申请单 --------------------
CREATE TABLE IF NOT EXISTS sm_check_order (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  consult_id  BIGINT NOT NULL COMMENT '所属在线问诊记录',
  patient_id  BIGINT NOT NULL,
  doctor_id   BIGINT NOT NULL,
  item_ids    JSON   NOT NULL COMMENT '检查项目明细：[{"itemId":1,"itemName":"血常规","price":25.00}]',
  ai_reason   VARCHAR(1000) COMMENT 'AI建议理由（为什么查）',
  status      VARCHAR(30) NOT NULL DEFAULT 'PENDING_CONFIRM'
              COMMENT 'PENDING_CONFIRM=AI建议待医生签发 / ISSUED=已签发 / DONE=报告已上传',
  created_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  issued_at   TIMESTAMP NULL,
  done_at     TIMESTAMP NULL,
  KEY idx_consult (consult_id),
  KEY idx_patient (patient_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检查申请单';

-- -------------------- 3. sm_report 扩展：关联问诊/申请单 + 解读 --------------------
ALTER TABLE sm_report
  ADD COLUMN consult_id     BIGINT NULL COMMENT '关联在线问诊记录' AFTER patient_id,
  ADD COLUMN check_order_id BIGINT NULL COMMENT '关联检查申请单' AFTER consult_id,
  ADD COLUMN analyze_text   TEXT NULL COMMENT 'AI多模态解读文本' AFTER image_meta,
  ADD COLUMN analyze_status VARCHAR(20) NOT NULL DEFAULT 'UPLOADED'
      COMMENT 'UPLOADED=已上传 / ANALYZED=AI已解读 / SIGNED=医生确认' AFTER analyze_text,
  ADD KEY idx_consult (consult_id),
  ADD KEY idx_check_order (check_order_id);

-- -------------------- 4. sm_online_consult_record 扩展：问诊阶段 --------------------
ALTER TABLE sm_online_consult_record
  ADD COLUMN check_stage VARCHAR(30) NOT NULL DEFAULT 'CONSULTING'
      COMMENT 'CONSULTING=面诊中 / CHECK_REQUESTED=已开检查 / CHECK_DONE=报告已上传 / REPORT_ANALYZED=报告已解读 / PRESCRIBED=已开处方 / FINISHED=结束' AFTER status;

-- -------------------- 5. 检查项目种子数据（覆盖主要科室，演示价格） --------------------
-- 检验类（检验科）
INSERT INTO sm_check_item (item_name, category, exec_room, scene, reference_price) VALUES
('血常规','检验','检验科','发热、感染筛查、贫血评估、炎症指标初筛、乏力',25.00),
('尿常规','检验','检验科','尿频尿急尿痛、血尿、泡沫尿、肾脏疾病筛查、腰痛',15.00),
('便常规+隐血','检验','检验科','腹痛腹泻、便血黑便、消化道出血筛查、消瘦',15.00),
('肝功能','检验','检验科','乏力纳差、黄疸、肝病史、长期用药监测、右上腹痛',60.00),
('肾功能','检验','检验科','水肿、排尿异常、高血压糖尿病随访、腰痛',40.00),
('血糖+糖化血红蛋白','检验','检验科','多饮多尿多食、体重下降、肥胖、糖尿病筛查与随访',50.00),
('血脂四项','检验','检验科','肥胖、高血压、冠心病风险评估、黄色瘤',60.00),
('电解质','检验','检验科','呕吐腹泻、心慌乏力、进食差、使用利尿剂',35.00),
('甲状腺功能','检验','检验科','心慌手抖消瘦、乏力怕冷、颈部肿大、情绪异常',120.00),
('心肌酶谱','检验','检验科','胸痛胸闷、心悸、疑似心肌损伤排查',90.00),
('凝血功能','检验','检验科','出血倾向、牙龈出血、术前评估、抗凝监测',80.00),
('C反应蛋白+血沉','检验','检验科','发热原因待查、炎症活动度评估、关节肿痛',40.00),
('肿瘤标志物','检验','检验科','肿瘤筛查与术后随访、不明原因消瘦',200.00),
('传染病筛查','检验','检验科','术前检查、输血前、职业暴露评估',150.00),
('过敏原检测','检验','检验科','反复皮疹、荨麻疹、过敏性鼻炎哮喘排查',180.00),
('幽门螺杆菌检测','检验','检验科','反复胃痛胃胀、反酸、消化性溃疡随访',120.00);

-- 影像类（放射科）
INSERT INTO sm_check_item (item_name, category, exec_room, scene, reference_price) VALUES
('胸片','影像','放射科','咳嗽咳痰、胸痛、发热排查肺部感染、气胸',90.00),
('胸部CT','影像','放射科','胸片异常需明确性质、肺结节随访、胸部外伤、咯血',350.00),
('头颅CT','影像','放射科','头痛呕吐、头部外伤、意识障碍、卒中排查',350.00),
('腹部CT','影像','放射科','腹痛原因待查、腹部占位、外伤后评估',450.00),
('脊柱MRI','影像','放射科','腰腿痛麻木、椎间盘突出、脊柱外伤',500.00),
('头颅MRI','影像','放射科','神经系统症状、癫痫、反复头痛、占位性病变排查',600.00),
('骨关节X线','影像','放射科','外伤骨折排查、关节肿痛、骨骼畸形',80.00),
('腹部B超','影像','放射科','腹痛腹胀、肝胆胰脾肾体检、占位筛查',120.00),
('泌尿系B超','影像','放射科','排尿异常、血尿、肾结石输尿管结石排查',120.00),
('甲状腺/颈部B超','影像','放射科','颈部肿大、甲状腺结节、颈部淋巴结',110.00),
('乳腺B超','影像','放射科','乳腺肿块疼痛、乳腺结节筛查随访',120.00),
('心脏彩超','影像','放射科','心慌气促、心脏杂音、高血压心脏评估',220.00),
('妇科B超','影像','放射科','月经异常、下腹痛、盆腔包块、早孕检查',130.00),
('血管彩超','影像','放射科','下肢肿痛、静脉曲张、深静脉血栓排查',200.00);

-- 功能检查类（功能检查科）
INSERT INTO sm_check_item (item_name, category, exec_room, scene, reference_price) VALUES
('心电图','功能检查','功能检查科','心慌心悸、胸痛胸闷、术前评估、心律失常筛查',30.00),
('动态心电图','功能检查','功能检查科','阵发性心慌、一过性头晕黑矇、心律失常捕捉',200.00),
('肺功能','功能检查','功能检查科','慢性咳嗽气喘、慢阻肺哮喘评估、术前肺功能',120.00),
('脑电图','功能检查','功能检查科','癫痫、意识障碍、抽搐原因排查',180.00),
('肌电图','功能检查','功能检查科','肢体麻木无力、肌肉萎缩、周围神经病变',300.00),
('骨密度','功能检查','功能检查科','腰背痛、骨质疏松筛查、绝经后女性、长期激素使用',150.00),
('胃肠镜','功能检查','功能检查科','便血黑便、反复腹痛、消化道肿瘤筛查、吞咽困难',600.00),
('喉镜','功能检查','功能检查科','声音嘶哑、咽喉异物感、吞咽疼痛',150.00),
('眼底检查','功能检查','功能检查科','视力下降、糖尿病视网膜病变筛查、高血压眼底',80.00);
