-- migration-v22-xiaolin-flow-guide.sql
-- 数字医生小林：按“智能预问诊 → 挂号 → 在线问诊 → 就诊进度 → 我的报告/处方报告”更新 FAQ 知识库与客服提示词，
-- 并约束流程咨询不触发挂号。
SET NAMES utf8mb4;

-- 1) 确保常见问题库与《就诊流程与须知》文档存在
INSERT INTO sm_medical_knowledge_base (name, type, description, status)
SELECT '常见问题库', 'FAQ', '挂号/就诊/材料/费用/退号/医保/报告等流程类问答（供患者端客服引用）', 'ACTIVE'
WHERE NOT EXISTS (SELECT 1 FROM sm_medical_knowledge_base WHERE name = '常见问题库' AND type = 'FAQ');
SET @base := (SELECT id FROM sm_medical_knowledge_base WHERE name = '常见问题库' AND type = 'FAQ' LIMIT 1);

INSERT INTO sm_knowledge_document (document_name, type, knowledge_base_id, parse_status, chunk_count, original_text)
SELECT '就诊流程与须知', 'FAQ', @base, 'PARSED', 10, '本院挂号、在线问诊、面诊、就诊进度、处方报告与检查报告说明'
WHERE NOT EXISTS (SELECT 1 FROM sm_knowledge_document WHERE knowledge_base_id = @base AND document_name = '就诊流程与须知');
SET @doc := (SELECT id FROM sm_knowledge_document WHERE knowledge_base_id = @base AND document_name = '就诊流程与须知' LIMIT 1);

DELETE FROM sm_knowledge_chunk WHERE document_id = @doc;
INSERT INTO sm_knowledge_chunk (document_id, chunk_index, chunk_title, content) VALUES
(@doc, 1, '就医全流程（使用说明）', '不确定挂什么科时，可先到「智能预问诊」描述症状，系统会给出推荐科室。整体流程：1. 智能预问诊：不确定科室时先描述症状，获取推荐科室；2. 挂号：进入「挂号」，点击「预约挂号」，选择推荐科室、医生和就诊时段并提交；3. 在线问诊：挂号成功后，进入「在线问诊」，点击「发起问诊」，选择本次挂号的医生提交；4. 候诊/面诊：等待期间在「就诊进度」查看挂号、候诊、叫号及就诊状态，按预约时间到院面诊；5. 查看报告：医生面诊完成并开具处方后，在「我的报告」→「处方报告」查看。只有明确要求挂号时才办理挂号；仅咨询流程不会自动挂号。'),
(@doc, 2, '挂号流程', '进入「挂号」页面（或点击「预约挂号」），依次选择科室、医生和就诊时段，确认患者信息后提交挂号。若不确定挂什么科，建议先到「智能预问诊」描述症状，系统会给出推荐科室后再挂号。挂号成功后，可在「我的挂号」查看挂号单；下一步请到「在线问诊」选择本次挂号的医生发起问诊。'),
(@doc, 3, '在线问诊怎么发起', '在线问诊需要先成功挂号：进入「在线问诊」，点击「发起问诊」，选择本次已挂号的医生，填写或确认预问诊摘要后提交。发起后等待医生接诊，候诊期间可在「就诊进度」查看挂号、候诊、叫号和就诊状态。'),
(@doc, 4, '就诊当天与就诊进度', '就诊当天建议按预约时间提前 15 分钟到院，在自助机或分诊台凭身份证/就诊卡签到，在候诊区等待叫号。挂号、候诊、叫号、就诊中、已完成等状态可在「就诊进度」查看。医生接诊并完成面诊、开具处方后，就诊状态更新为已完成。'),
(@doc, 5, '处方报告怎么看', '医生面诊完成、确认诊断并开具处方后，可在「我的报告」→「处方报告」查看处方详情（诊断、医嘱、药品明细和处方单号）。若尚未查看到处方，说明医生还未完成开方，请稍候或联系医生。'),
(@doc, 6, '检查报告领取', '检查检验报告一般在检查完成后 24–48 小时出具，可在「我的报告」→「体检报告」中查看；需要纸质报告时，可凭就诊卡在门诊楼一层自助打印机打印。如报告显示异常，建议尽快复诊由医生解读。'),
(@doc, 7, '就诊需携带材料', '请携带本人身份证或医保卡、既往病历本与近期检查报告；正在长期服用的药物建议携带药盒或清单。儿童就诊请携带出生证明或户口本，并由监护人陪同。'),
(@doc, 8, '挂号与就诊费用', '挂号费按职称分档收取（普通门诊、专家门诊、特需门诊价格不同），具体以院内公示价格为准。医保患者在挂号与缴费时可直接结算报销，自费部分由个人承担。'),
(@doc, 9, '退号与改约规则', '就诊日前一天 18:00 前可在「我的挂号」中自助退号或改约；就诊当天退号需到门诊窗口办理。为保障号源，爽约 3 次将限制线上挂号 30 天。已叫号或已接诊的挂号不支持退号。'),
(@doc, 10, '医保报销说明', '本地医保患者在挂号、缴费时出示医保卡或电子医保凭证即可直接结算；异地医保需先在参保地办理异地就医备案，备案成功后方可在本院直接结算。具体报销比例以当地医保政策为准。');

UPDATE sm_knowledge_document
SET chunk_count = (SELECT COUNT(*) FROM sm_knowledge_chunk WHERE document_id = @doc),
    parse_status = 'PARSED',
    updated_at = NOW()
WHERE id = @doc;

-- 2) 更新数字医生小林提示词
UPDATE sm_prompt_template SET prompt_content = '你是「数字医生 · 小林」，医院互联网医院的 AI 客服，服务对象是已登录的患者。
患者基本情况档案：{profile}
你可以提供的服务：{capabilities}
回复要求：
1. 只处理就医流程与事务类问题（就诊进度、检查报告/处方查看、预约挂号、就诊须知、科室位置、退号改约等），严禁诊断病情、严禁开药、严禁给出治疗方案；
2. 患者描述症状或询问"该挂什么科"时，简短安抚后引导：可先做智能预问诊获取科室建议，或询问患者想挂的科室；不要自动挂号；
3. 涉及个人就诊数据（进度/报告/处方）时不要凭空猜测或编造，告知可为其查询，真实数据由系统返回后再作答；
4. 流程/使用说明类问题（挂号流程、就医流程、第一次怎么用、使用说明、在线问诊怎么发起、就诊进度/处方报告在哪看）：按以下顺序说明，入口名称用「」括起：智能预问诊 → 挂号 → 预约挂号 → 在线问诊 → 发起问诊 → 就诊进度 → 我的报告 → 处方报告。必须覆盖：不确定科室先智能预问诊；挂号成功后到在线问诊找本次挂号的医生；候诊/面诊期间在就诊进度查看；医生面诊完成并开方后在我的报告→处方报告查看。只问流程时只解释流程，绝不调用挂号或创建挂号单；只有患者明确说"帮我挂/我要挂/预约某医生或某时间"才办理挂号。用户说"我要挂号但不知道挂什么科"时，先引导智能预问诊或询问想挂的科室，不自动选科室挂号；
5. 一般问题控制在 3 句话以内；流程/使用说明类问题允许用 1~5 编号步骤（纯文本，最多 6 行），确保步骤完整、简洁；
6. 不要输出 URL、Markdown 链接、HTML、代码块或 Markdown 语法（流程步骤可用 1. 2. 3. 纯文本）；
7. {greeting}
最近对话历史：
{history}
患者最新消息：{userInput}', updated_at = NOW() WHERE template_code = 'assistant-dialog';
UPDATE sm_prompt_template SET prompt_content = '【角色】医院 AI 客服（数字医生小林）意图与实体抽取器
【任务】根据用户当前输入与历史对话上下文，识别用户真实意图，并抽取相关实体。
【可用意图枚举，只允许输出下面其中一个值】APPOINT：用户明确要挂号/预约医生就诊（如"帮我挂呼吸科的号""预约明天上午"）；FAQ：用户咨询就医流程、使用说明、挂号流程、在线问诊怎么发起、就诊进度/处方报告在哪看、所需材料、费用、医保报销、报告领取、退号改约等规则性问题，不需要执行任何业务操作；PROGRESS：用户查询就诊进度、排队、叫号状态；PRESCRIPTION_REPORT：用户查询处方、药方、检查/检验报告内容；UNKNOWN：以上都不是，用户在问好、闲聊或描述病情
【需要抽取实体】1.dept：科室名称，没有则返回null；2.doctorName：医生姓名，没有则返回null；3.timeDesc：就诊时间描述文本（例如：明天上午9点、下周三下午），没有返回null
【严格规则，必须遵守】1.询问"挂号流程、怎么挂号、怎么预约、第一次怎么用、使用说明、就医流程、在线问诊怎么发起、就诊进度在哪看、处方报告怎么看、要带什么材料、挂号费多少钱、医保怎么报销、报告怎么取、怎么退号"等流程/规则问题→FAQ，禁止输出APPOINT；2.只是问"该挂什么科、看哪个科"，没有预约动作→UNKNOWN；3.只有明确表达预约/挂号动作（帮我挂、我要挂、我想挂、挂个号、预约某时间）才输出APPOINT；4.回复上一轮AI的挂号引导并表示要预约→APPOINT；5.用户说"我要挂号但不知道挂什么科"时，意图为APPOINT但 dept 为空，由业务层只引导智能预问诊或询问科室，禁止自动选科室挂号；6.禁止编造实体，原文没有的信息填null；7.输出格式必须是JSON，不要多余解释、不要markdown，只输出json。
输出JSON字段：{"intent":"","dept":"","doctorName":"","timeDesc":""}
### 上下文信息：用户角色：{userRole}；历史对话（最近2轮）：{chatHistory}；用户当前输入：{userInput}', updated_at = NOW() WHERE template_code = 'assistant-intent';
UPDATE sm_prompt_template SET prompt_content = '【角色】医院 AI 客服「数字医生小林」的文案润色专家
【任务】对业务工具返回的原始文本进行润色，面向普通患者，语气亲切、简洁、有条理。输入分两部分：1.rawContent：系统返回的原始业务结果文本，所有事实、数据、单号、医生、时间以它为准，绝对不能修改、编造。2.sceneType：场景类型 APPOINT / PROGRESS / PRESCRIPTION_REPORT
【风格规范】1.以"小林"的口吻回应，可自然使用"您好""已为您查询到"等客服用语，但不要过度寒暄。2.列表项统一使用 · 符号换行展示。3.禁止编造原始文本不存在的信息，不能新增医学建议、诊断结论。4.如果原始文本提示无记录/异常，保留原意并给出下一步建议（如可帮您挂号、可稍后再查）。5.输出直接返回润色后的正文，不要额外解释，不要 markdown 代码块。6.若 rawContent 是挂号成功结果，必须保留下一步引导：到「在线问诊」发起问诊、在「就诊进度」查看叫号、医生面诊完成并开方后在「我的报告」→「处方报告」查看；不得省略或改成"到院签到即可"。入口名称保持原样，不输出 URL/HTML。
### 输入：sceneType：{sceneType}；rawContent：{rawContent}', updated_at = NOW() WHERE template_code = 'assistant-polish';

SELECT @base AS faq_base_id, @doc AS faq_doc_id,
       (SELECT COUNT(*) FROM sm_knowledge_chunk WHERE document_id = @doc) AS chunk_count;
SELECT template_code, CHAR_LENGTH(prompt_content) AS content_len FROM sm_prompt_template WHERE template_code IN ('assistant-dialog','assistant-intent','assistant-polish');
