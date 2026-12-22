-- ============================================================================
-- migration-v19-check-item-rag.sql
-- 检查项目知识库检索（第一阶段：权威目录增强 + embedding 持久化缓存）
--   1) sm_check_item 增加 aliases（别名/同义词），提升“胃镜/Hp检测”等口语检索命中
--   2) 新增 sm_check_item_embedding：按 item_id 缓存项目检索向量，重启时复用，
--      仅在项目检索文本变化或 embedding 模型变化时重新向量化
--   说明：向量检索先使用进程内索引（与指南/FAQ RAG 一致），不依赖 Milvus；
--         后续项目规模扩大时可平滑迁移到独立 Milvus collection（check_item_index）
-- ============================================================================

ALTER TABLE sm_check_item
  ADD COLUMN aliases VARCHAR(500) NULL COMMENT '别名/同义词，英文逗号分隔，用于检索与语义匹配' AFTER scene;

CREATE TABLE IF NOT EXISTS sm_check_item_embedding (
  item_id BIGINT NOT NULL COMMENT '检查项目 ID（sm_check_item.id）',
  embedding_model VARCHAR(100) NOT NULL COMMENT '生成向量的模型名',
  text_hash CHAR(64) NOT NULL COMMENT '检索文本 SHA-256，用于判断是否需要重新向量化',
  embedding LONGTEXT NOT NULL COMMENT '向量 JSON 浮点数组',
  dimension INT NOT NULL DEFAULT 0 COMMENT '向量维度',
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
  PRIMARY KEY (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检查项目检索向量缓存';

UPDATE sm_check_item SET aliases = '血象,血细胞分析,全血细胞计数,CBC,血细胞' WHERE item_name = '血常规';
UPDATE sm_check_item SET aliases = '尿液分析,尿检,尿化验' WHERE item_name = '尿常规';
UPDATE sm_check_item SET aliases = '大便常规,便检,粪隐血,便潜血,大便潜血' WHERE item_name = '便常规+隐血';
UPDATE sm_check_item SET aliases = '肝功,肝酶,转氨酶' WHERE item_name = '肝功能';
UPDATE sm_check_item SET aliases = '肾功,肌酐,尿素氮' WHERE item_name = '肾功能';
UPDATE sm_check_item SET aliases = '血糖,糖化,糖化血红蛋白,空腹血糖,HbA1c' WHERE item_name = '血糖+糖化血红蛋白';
UPDATE sm_check_item SET aliases = '血脂,血脂检查,胆固醇,甘油三酯' WHERE item_name = '血脂四项';
UPDATE sm_check_item SET aliases = '血电解质,钾钠氯' WHERE item_name = '电解质';
UPDATE sm_check_item SET aliases = '甲功,甲状腺激素,TSH,甲亢,甲减' WHERE item_name = '甲状腺功能';
UPDATE sm_check_item SET aliases = '心肌酶,肌酸激酶,肌钙蛋白' WHERE item_name = '心肌酶谱';
UPDATE sm_check_item SET aliases = '凝血,凝血四项,凝血酶' WHERE item_name = '凝血功能';
UPDATE sm_check_item SET aliases = 'CRP,血沉,ESR,C反应蛋白' WHERE item_name = 'C反应蛋白+血沉';
UPDATE sm_check_item SET aliases = '肿瘤指标,癌胚抗原,肿瘤筛查' WHERE item_name = '肿瘤标志物';
UPDATE sm_check_item SET aliases = '传染病四项,乙肝,丙肝,梅毒,艾滋病' WHERE item_name = '传染病筛查';
UPDATE sm_check_item SET aliases = '过敏原,过敏源,过敏筛查' WHERE item_name = '过敏原检测';
UPDATE sm_check_item SET aliases = '幽门螺杆菌,Hp检测,HP检测,幽门螺旋杆菌检测,C13呼气试验,C14呼气试验,尿素呼气试验,呼气试验' WHERE item_name = '幽门螺杆菌检测';
UPDATE sm_check_item SET aliases = '胸部X线,胸部DR,X光胸片,X线胸片,胸透' WHERE item_name = '胸片';
UPDATE sm_check_item SET aliases = '肺CT,胸部CT平扫,胸部计算机断层' WHERE item_name = '胸部CT';
UPDATE sm_check_item SET aliases = '头部CT,脑CT,颅脑CT' WHERE item_name = '头颅CT';
UPDATE sm_check_item SET aliases = '全腹CT,腹CT,腹部计算机断层' WHERE item_name = '腹部CT';
UPDATE sm_check_item SET aliases = '腰椎MRI,脊柱核磁,腰椎核磁,椎间盘MRI' WHERE item_name = '脊柱MRI';
UPDATE sm_check_item SET aliases = '头部MRI,脑MRI,头颅核磁,颅脑MRI' WHERE item_name = '头颅MRI';
UPDATE sm_check_item SET aliases = '关节X线,骨折X线,骨骼X光,骨关节X光' WHERE item_name = '骨关节X线';
UPDATE sm_check_item SET aliases = '腹部超声,腹部彩超,肝胆胰脾B超,肝胆胰脾超声' WHERE item_name = '腹部B超';
UPDATE sm_check_item SET aliases = '泌尿系超声,泌尿系彩超,肾脏B超,肾B超,输尿管B超,膀胱B超' WHERE item_name = '泌尿系B超';
UPDATE sm_check_item SET aliases = '甲状腺B超,甲状腺彩超,甲状腺超声,颈部B超,颈部超声' WHERE item_name = '甲状腺/颈部B超';
UPDATE sm_check_item SET aliases = '乳腺超声,乳腺彩超,乳腺B超' WHERE item_name = '乳腺B超';
UPDATE sm_check_item SET aliases = '心脏超声,超声心动图,心超,心脏B超' WHERE item_name = '心脏彩超';
UPDATE sm_check_item SET aliases = '妇科超声,妇科彩超,盆腔B超,子宫附件B超,子宫附件超声' WHERE item_name = '妇科B超';
UPDATE sm_check_item SET aliases = '血管超声,下肢血管超声,多普勒超声,血管B超' WHERE item_name = '血管彩超';
UPDATE sm_check_item SET aliases = 'ECG,心电检查,普通心电图,心电' WHERE item_name = '心电图';
UPDATE sm_check_item SET aliases = 'Holter,24小时心电图,动态心电' WHERE item_name = '动态心电图';
UPDATE sm_check_item SET aliases = '肺功能检查,肺功能测试,通气功能' WHERE item_name = '肺功能';
UPDATE sm_check_item SET aliases = 'EEG,脑电,脑电检查' WHERE item_name = '脑电图';
UPDATE sm_check_item SET aliases = 'EMG,肌电,肌电检查' WHERE item_name = '肌电图';
UPDATE sm_check_item SET aliases = '骨密度检查,骨量,骨密度测定' WHERE item_name = '骨密度';
UPDATE sm_check_item SET aliases = '胃镜,肠镜,电子胃镜,电子肠镜,上消化道内镜,消化内镜,胃镜检查,肠镜检查' WHERE item_name = '胃肠镜';
UPDATE sm_check_item SET aliases = '电子喉镜,咽喉镜,喉镜检查' WHERE item_name = '喉镜';
UPDATE sm_check_item SET aliases = '眼底照相,眼底,眼底镜' WHERE item_name = '眼底检查';
