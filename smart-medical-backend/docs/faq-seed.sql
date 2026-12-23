-- FAQ 知识库种子数据（常见问题库：流程/材料/费用/退号/医保/报告/挂号缴费）
-- 已按“智能预问诊 → 挂号并缴费 → 在线问诊 → 就诊进度 → 我的报告/处方报告”更新
SET NAMES utf8mb4;
INSERT INTO sm_medical_knowledge_base (name, type, description, status)
SELECT '常见问题库', 'FAQ', '挂号/就诊/材料/费用/退号/医保/报告等流程类问答（供患者端客服引用）', 'ACTIVE'
WHERE NOT EXISTS (SELECT 1 FROM sm_medical_knowledge_base WHERE name = '常见问题库' AND type = 'FAQ');
SET @base := (SELECT id FROM sm_medical_knowledge_base WHERE name = '常见问题库' AND type = 'FAQ' LIMIT 1);
INSERT INTO sm_knowledge_document (document_name, type, knowledge_base_id, parse_status, chunk_count, original_text)
SELECT '就诊流程与须知', 'FAQ', @base, 'PARSED', 11, '本院挂号、在线支付、在线问诊、面诊、就诊进度、处方报告与检查报告说明'
WHERE NOT EXISTS (SELECT 1 FROM sm_knowledge_document WHERE knowledge_base_id = @base AND document_name = '就诊流程与须知');
SET @doc := (SELECT id FROM sm_knowledge_document WHERE knowledge_base_id = @base AND document_name = '就诊流程与须知' LIMIT 1);
DELETE FROM sm_knowledge_chunk WHERE document_id = @doc;
INSERT INTO sm_knowledge_chunk (document_id, chunk_index, chunk_title, content) VALUES
(@doc, 1, '就医全流程（使用说明）', '不确定挂什么科时，可先到「智能预问诊」描述症状，系统会给出推荐科室。整体流程：1. 智能预问诊：不确定科室时先描述症状，获取推荐科室；2. 挂号并缴费：进入「挂号」，点击「预约挂号」，选择推荐科室、医生和就诊时段并提交；提交后为待支付，需在「我的挂号」或聊天卡片点击「去支付」，15 分钟内完成挂号费支付，支付成功后才算挂号成功；3. 在线问诊：支付成功后，进入「在线问诊」，点击「发起问诊」，选择本次挂号的医生提交；4. 候诊/面诊：等待期间在「就诊进度」查看挂号、候诊、叫号及就诊状态，按预约时间到院面诊；5. 查看报告：医生面诊完成并开具处方后，在「我的报告」→「处方报告」查看。只有明确要求挂号时才办理挂号；仅咨询流程不会自动挂号。'),
(@doc, 2, '挂号流程', '进入「挂号」页面（或点击「预约挂号」），依次选择科室、医生和就诊时段，确认患者信息后提交挂号。若不确定挂什么科，建议先到「智能预问诊」描述症状，系统会给出推荐科室后再挂号。提交后挂号单为待支付状态，请在 15 分钟内到「我的挂号」或聊天卡片点击「去支付」完成挂号费支付；支付成功后才算挂号成功，之后可在「在线问诊」选择本次挂号的医生发起问诊。'),
(@doc, 3, '在线问诊怎么发起', '在线问诊需要先成功挂号并完成挂号费支付：进入「在线问诊」，点击「发起问诊」，选择本次已挂号且已支付的医生，填写或确认预问诊摘要后提交。发起后等待医生接诊，候诊期间可在「就诊进度」查看挂号、候诊、叫号和就诊状态。'),
(@doc, 4, '就诊当天与就诊进度', '就诊当天建议按预约时间提前 15 分钟到院，在自助机或分诊台凭身份证/就诊卡签到，在候诊区等待叫号。挂号、候诊、叫号、就诊中、已完成等状态可在「就诊进度」查看。医生接诊并完成面诊、开具处方后，就诊状态更新为已完成。'),
(@doc, 5, '处方报告怎么看', '医生面诊完成、确认诊断并开具处方后，可在「我的报告」→「处方报告」查看处方详情（诊断、医嘱、药品明细和处方单号）。若尚未查看到处方，说明医生还未完成开方，请稍候或联系医生。'),
(@doc, 6, '挂号缴费怎么操作', '挂号提交后为「待支付」状态，请在 15 分钟内完成支付：可打开「我的挂号」找到该挂号单点击「去支付」，或在聊天卡片中点击「去支付」，进入收银台后点击「确认支付」完成缴费。支付成功后挂号单变为待就诊，才算挂号成功；超过 15 分钟未支付，号源会自动释放，需要重新挂号。支付成功后可在「在线问诊」发起问诊，候诊期间在「就诊进度」查看叫号。已支付挂号暂不支持在线取消或退款，如需帮助请联系医院。'),
(@doc, 7, '检查报告领取', '检查检验报告一般在检查完成后 24–48 小时出具，可在「我的报告」→「体检报告」中查看；需要纸质报告时，可凭就诊卡在门诊楼一层自助打印机打印。如报告显示异常，建议尽快复诊由医生解读。'),
(@doc, 8, '就诊需携带材料', '请携带本人身份证或医保卡、既往病历本与近期检查报告；正在长期服用的药物建议携带药盒或清单。儿童就诊请携带出生证明或户口本，并由监护人陪同。'),
(@doc, 9, '挂号与就诊费用', '挂号费按职称分档收取（普通门诊、专家门诊、特需门诊价格不同），具体以院内公示价格为准。挂号费在提交挂号后在线支付；医保患者在挂号与缴费时可直接结算报销，自费部分由个人承担。'),
(@doc, 10, '退号与改约规则', '待支付挂号可在「我的挂号」中直接取消，取消后号源释放。已支付挂号暂不支持在线取消或退款，如需帮助请联系医院；就诊日前一天 18:00 前可在「我的挂号」中自助改约。为保障号源，爽约 3 次将限制线上挂号 30 天。已叫号或已接诊的挂号不支持改约。'),
(@doc, 11, '医保报销说明', '本地医保患者在挂号、缴费时出示医保卡或电子医保凭证即可直接结算；异地医保需先在参保地办理异地就医备案，备案成功后方可在本院直接结算。具体报销比例以当地医保政策为准。');
UPDATE sm_knowledge_document SET chunk_count = (SELECT COUNT(*) FROM sm_knowledge_chunk WHERE document_id = @doc), parse_status = 'PARSED', updated_at = NOW() WHERE id = @doc;
SELECT @base AS faq_base_id, @doc AS faq_doc_id, (SELECT COUNT(*) FROM sm_knowledge_chunk WHERE document_id = @doc) AS chunk_count;
