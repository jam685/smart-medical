package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.module.ai.agent.llm.LlmClientService;
import com.hospital.smartmedical.module.ai.agent.llm.PromptTemplateLoader;
import com.hospital.smartmedical.module.ai.agent.rag.CheckItemRagService;
import com.hospital.smartmedical.module.ai.agent.rag.CheckItemRagService.ItemCandidate;
import com.hospital.smartmedical.module.ai.agent.rag.ClinicalRagService;
import com.hospital.smartmedical.module.doctor.entity.Doctor;
import com.hospital.smartmedical.module.doctor.mapper.DoctorMapper;
import com.hospital.smartmedical.module.medicalnote.entity.MedicalNote;
import com.hospital.smartmedical.module.medicalnote.mapper.MedicalNoteMapper;
import com.hospital.smartmedical.module.onlineconsult.entity.ConsultMessage;
import com.hospital.smartmedical.module.onlineconsult.entity.OnlineConsultRecord;
import com.hospital.smartmedical.module.onlineconsult.mapper.ConsultMessageMapper;
import com.hospital.smartmedical.module.onlineconsult.mapper.OnlineConsultRecordMapper;
import com.hospital.smartmedical.module.patient.entity.Patient;
import com.hospital.smartmedical.module.patient.mapper.PatientMapper;
import com.hospital.smartmedical.module.preconsult.entity.PreConsult;
import com.hospital.smartmedical.module.preconsult.mapper.PreConsultMapper;
import com.hospital.smartmedical.module.report.entity.Report;
import com.hospital.smartmedical.module.report.mapper.ReportMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 检查需求评估（assess）服务：判断层。
 *
 * <p>职责：基于问诊记录、患者档案、预问诊摘要、历史病历、已有检查单/报告和
 * 临床指南 RAG 检索结果，输出结构化的检查评估结果。模型只提供判断建议，
 * 医生审核后才进入后续发消息/开申请单流程；本服务本身不发送消息、不创建申请单。</p>
 *
 * <p>安全约束：
 * 1) 推荐检查只能来自本次检查项目检索召回的候选（候选来自 sm_check_item 中 ACTIVE 的真实项目）；
 * 2) 每条检查建议必须引用本次检索到的指南片段（GUIDE-{chunkId}），否则被移除；
 * 3) 未检索到达到阈值的指南片段时，除 URGENT/ASK_MORE 外降级为 MANUAL_REVIEW；
 * 4) READY_DIAGNOSIS 仅是诊断草稿，仍需医生确认。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckAssessmentService {

    public static final String STAGE_ASK_MORE = "ASK_MORE";
    public static final String STAGE_RECOMMEND_TESTS = "RECOMMEND_TESTS";
    public static final String STAGE_NO_TEST = "NO_TEST";
    public static final String STAGE_AWAIT_REPORT = "AWAIT_REPORT";
    public static final String STAGE_READY_DIAGNOSIS = "READY_DIAGNOSIS";
    public static final String STAGE_URGENT = "URGENT";
    /** 指南未覆盖/依据不足，交给医生人工判断 */
    public static final String STAGE_MANUAL_REVIEW = "MANUAL_REVIEW";

    private static final Set<String> VALID_STAGES = Set.of(
            STAGE_ASK_MORE, STAGE_RECOMMEND_TESTS, STAGE_NO_TEST, STAGE_AWAIT_REPORT,
            STAGE_READY_DIAGNOSIS, STAGE_URGENT, STAGE_MANUAL_REVIEW);
    private static final Set<String> VALID_LIKELIHOODS = Set.of("HIGH", "MEDIUM", "LOW");
    private static final Set<String> VALID_PRIORITIES = Set.of("URGENT", "ROUTINE", "OPTIONAL");
    private static final Set<String> VALID_EVIDENCE_LEVELS = Set.of("GUIDELINE_DIRECT", "GUIDELINE_INFERENCE");

    private static final String PROMPT_CODE = "check-assess";
    private static final int MAX_MESSAGES = 20;
    private static final int MAX_MSG_LEN = 600;
    private static final int MAX_PRE_CONSULT = 10;
    private static final int MAX_RAG_SOURCES = 5;
    private static final int MAX_HYPOTHESES = 6;
    private static final int MAX_TESTS = 10;
    private static final int MAX_LIST_ITEMS = 10;
    private static final int MAX_REPORT_TEXT = 1500;
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 医生编辑中的患者回复草稿最大长度（与前端输入框保持一致） */
    private static final int MAX_REPLY_DRAFT_LEN = 2000;

    /** 指南检索最低相似度；低于该值的片段不会注入提示词，也不会被当作引用依据。 */
    @Value("${ai.check-assess.min-rag-score:0.35}")
    private double minRagScore;

    /** 检查项目候选检索：最多注入提示词的候选项目数（目录增长时保持提示词稳定） */
    @Value("${ai.check-assess.item-top-k:15}")
    private int itemTopK;

    /** 检查项目候选检索最低综合分；低于该分的项目不进入候选 */
    @Value("${ai.check-assess.min-item-score:0.2}")
    private double minItemScore;

    private final CheckItemMapper checkItemMapper;
    private final CheckAssessmentMapper checkAssessmentMapper;
    private final CheckOrderMapper checkOrderMapper;
    private final OnlineConsultRecordMapper consultRecordMapper;
    private final ConsultMessageMapper consultMessageMapper;
    private final PreConsultMapper preConsultMapper;
    private final MedicalNoteMapper medicalNoteMapper;
    private final ReportMapper reportMapper;
    private final PatientMapper patientMapper;
    private final DoctorMapper doctorMapper;
    private final ClinicalRagService clinicalRagService;
    private final CheckItemRagService checkItemRagService;
    private final PromptTemplateLoader promptTemplateLoader;
    private final LlmClientService llmClientService;
    private final ObjectMapper objectMapper;

    /**
     * 对一次问诊执行检查需求评估。
     *
     * @param doctorId  当前医生 ID（必须是该问诊的接诊医生）
     * @param consultId 问诊记录 ID
     * @return 结构化评估结果（结果快照落库并带 assessmentId；不自动开单、不发送消息）
     */
    public CheckAssessmentResult assess(Long doctorId, Long consultId) {
        OnlineConsultRecord record = consultRecordMapper.selectById(consultId);
        if (record == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        // 只有接诊医生本人可以评估自己的问诊
        if (doctorId == null || record.getDoctorId() == null || !record.getDoctorId().equals(doctorId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }

        Patient patient = patientMapper.selectById(record.getPatientId());
        Doctor doctor = doctorMapper.selectById(doctorId);
        // 权威目录仍全量加载，但只用于“候选解析 + 校验”，不再整表注入提示词
        List<CheckItem> activeCatalog = loadActiveCatalog();
        List<ConsultMessage> messages = loadMessages(consultId);
        String preConsultSummary = buildPreConsultSummary(record);
        String medicalHistory = buildMedicalHistory(record.getPatientId());
        List<CheckOrder> orders = loadOrders(consultId);
        List<Report> reports = loadReports(consultId);

        // 1) 临床指南 RAG：提供“是否需要检查、依据哪条指南”
        String ragQuery = buildRagQuery(record, messages, preConsultSummary);
        List<ClinicalRagService.ClinicalMatch> ragMatches =
                clinicalRagService.search(ragQuery, MAX_RAG_SOURCES, minRagScore);

        // 2) 检查项目候选检索：用患者情况 + 指南中出现的检查术语，从 ACTIVE 目录召回候选
        String itemSearchQuery = buildItemSearchQuery(ragQuery, ragMatches);
        List<CheckItemRagService.ItemCandidate> candidateHits = new ArrayList<>();
        try {
            int topK = Math.max(1, Math.min(itemTopK, 30));
            candidateHits = checkItemRagService.search(itemSearchQuery, topK, minItemScore);
        } catch (Exception e) {
            log.warn("[检查评估] 候选检查项目检索失败，本次不注入候选（不推荐检查）：consultId={} msg={}",
                    consultId, e.getMessage());
        }
        // 候选必须仍是 ACTIVE 目录项目，防止索引与目录短暂不一致
        List<CheckItem> candidateItems = resolveCandidateItems(candidateHits, activeCatalog);

        String prompt = buildPrompt(record, patient, doctor, messages, preConsultSummary,
                medicalHistory, orders, reports, candidateHits, ragMatches);

        CheckAssessmentResult result;
        if (prompt.isBlank()) {
            result = fallbackResult(consultId, ragMatches,
                    "提示词模板 check-assess 缺失或为空，未调用模型，请管理员配置后重试");
        } else if (llmClientService.isMockMode()) {
            result = mockResult(consultId, ragMatches);
        } else {
            try {
                // 模型偶发返回空内容、非 JSON 或因长度被截断：最多尝试 3 次，最后一次要求精简输出
                String llmOut = requestModelWithRetry(prompt, consultId);
                result = parseAndNormalize(llmOut, consultId, candidateItems, ragMatches);
            } catch (Exception e) {
                log.warn("[检查评估] 模型调用/解析失败（不自动开单）：consultId={} msg={}", consultId, e.getMessage());
                result = fallbackResult(consultId, ragMatches,
                        "模型调用或结果解析失败，未生成检查建议，请医生重试或人工判断");
            }
        }
        if (candidateHits.isEmpty()) {
            List<String> warnings = result.getWarnings() == null
                    ? new ArrayList<>() : new ArrayList<>(result.getWarnings());
            String emptyWarn = "未检索到候选检查项目，本次不推荐检查";
            if (!warnings.contains(emptyWarn)) {
                warnings.add(emptyWarn);
            }
            result.setWarnings(warnings);
        }
        result.setItemCandidates(toItemCandidateInfos(candidateHits));
        result.setAssessedAt(LocalDateTime.now().format(TS_FORMAT));
        Long lastPatientMessageId = lastPatientMessageId(messages);
        String contextSignature = CheckAssessmentSignature.build(lastPatientMessageId, reports);
        saveAssessment(result, doctorId, lastPatientMessageId, contextSignature);
        log.info("[检查评估] 完成：consultId={} doctorId={} assessmentId={} stage={} tests={} candidates={} sources={} guidelineAvailable={}",
                consultId, doctorId, result.getAssessmentId(), result.getStage(),
                result.getRecommendedTests().size(), candidateHits.size(), result.getSources().size(),
                result.isGuidelineAvailable());
        return result;
    }

    /**
     * 保存医生编辑中的患者回复草稿（按评估快照维度持久化，刷新后可恢复）。
     *
     * @param doctorId     当前医生 ID
     * @param assessmentId 评估记录 ID
     * @param draft        当前草稿文本；空字符串表示医生清空草稿；null 不允许
     */
    public void saveReplyDraft(Long doctorId, Long assessmentId, String draft) {
        CheckAssessmentRecord assessment = checkAssessmentMapper.selectById(assessmentId);
        if (assessment == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "检查需求评估记录不存在");
        }
        if (doctorId == null || !doctorId.equals(assessment.getDoctorId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅接诊医生本人可保存回复草稿");
        }
        OnlineConsultRecord consult = consultRecordMapper.selectById(assessment.getConsultId());
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "问诊记录不存在");
        }
        if (consult.getDoctorId() == null || !consult.getDoctorId().equals(doctorId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅接诊医生本人可保存回复草稿");
        }
        if ("CLOSED".equalsIgnoreCase(consult.getStatus())) {
            throw new IllegalStateException("问诊已关闭，不能保存回复草稿");
        }
        if (draft == null) {
            throw new IllegalStateException("草稿内容不能为空值");
        }
        if (draft.length() > MAX_REPLY_DRAFT_LEN) {
            throw new IllegalStateException("回复草稿不能超过 " + MAX_REPLY_DRAFT_LEN + " 字");
        }
        CheckAssessmentRecord update = new CheckAssessmentRecord();
        update.setId(assessmentId);
        update.setReplyDraftText(draft);
        update.setReplyDraftUpdatedAt(LocalDateTime.now());
        checkAssessmentMapper.updateById(update);
        log.info("[检查评估] 回复草稿已保存：assessmentId={} doctorId={} len={}",
                assessmentId, doctorId, draft.length());
    }

    /**
     * 保存评估快照，供医生确认签发申请单时进行归属/内容校验与审计追溯。
     * 落库失败不抛出异常（评估结果仍可查看），但会在 warnings 中提示且 assessmentId 为空。
     */
    private void saveAssessment(CheckAssessmentResult result, Long doctorId, Long lastPatientMessageId,
                                String contextSignature) {
        try {
            CheckAssessmentRecord record = new CheckAssessmentRecord();
            record.setConsultId(result.getConsultId());
            record.setDoctorId(doctorId);
            record.setStage(result.getStage());
            record.setGuidelineAvailable(result.isGuidelineAvailable());
            record.setLastPatientMessageId(lastPatientMessageId);
            record.setResultJson(objectMapper.writeValueAsString(result));
            record.setContextSignature(contextSignature);
            record.setCreatedAt(LocalDateTime.now());
            checkAssessmentMapper.insert(record);
            result.setAssessmentId(record.getId());
        } catch (Exception e) {
            log.warn("[检查评估] 评估快照落库失败（不自动开单）：consultId={} msg={}",
                    result.getConsultId(), e.getMessage());
            result.getWarnings().add("评估结果未保存，无法确认签发申请单，请重试");
        }
    }

    /**
     * 本次评估时最后一条患者消息 ID（没有患者消息返回 null）。
     */
    private Long lastPatientMessageId(List<ConsultMessage> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ConsultMessage m = messages.get(i);
            if ("PATIENT".equalsIgnoreCase(m.getSender())) {
                return m.getId();
            }
        }
        return null;
    }

    /**
     * 请求模型并确保得到可解析的 JSON 对象；失败时最多重试 3 次（第 3 次提示精简输出）。
     */
    private String requestModelWithRetry(String prompt, Long consultId) {
        String[] instructions = {
                "请严格按要求的 JSON 结构输出检查评估结果。",
                "上一条输出不是有效的 JSON 对象。请只输出一个符合要求的 JSON 对象，不要输出解释或 Markdown。",
                "请再次输出：必须是完整、可解析的 JSON 对象；优先保证 JSON 完整，patientReplyDraft 和 doctorSummary 尽量精简（各不超过200字），不要输出解释或 Markdown。"
        };
        String llmOut = "";
        for (int i = 0; i < instructions.length; i++) {
            llmOut = llmClientService.chat(prompt, instructions[i]);
            if (isUsableJson(llmOut)) {
                return llmOut;
            }
            log.warn("[检查评估] 模型第 {} 次输出为空或非有效 JSON：consultId={} len={}",
                    i + 1, consultId, llmOut == null ? 0 : llmOut.length());
        }
        return llmOut;
    }

    /**
     * 判断模型输出是否包含一个可解析的 JSON 对象。
     */
    private boolean isUsableJson(String llmOut) {
        JsonNode root = parseJson(llmOut);
        return root != null && root.isObject();
    }

    // ===================== 上下文装配 =====================

    /**
     * 加载 ACTIVE 检查项目目录（推荐检查只能从这里选择）。
     */
    private List<CheckItem> loadActiveCatalog() {
        return checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getStatus, "ACTIVE")
                .orderByAsc(CheckItem::getId));
    }

    private List<ConsultMessage> loadMessages(Long consultId) {
        return consultMessageMapper.selectList(new LambdaQueryWrapper<ConsultMessage>()
                .eq(ConsultMessage::getConsultId, consultId)
                .orderByAsc(ConsultMessage::getId));
    }

    private List<CheckOrder> loadOrders(Long consultId) {
        return checkOrderMapper.selectList(new LambdaQueryWrapper<CheckOrder>()
                .eq(CheckOrder::getConsultId, consultId)
                .orderByAsc(CheckOrder::getCreatedAt));
    }

    private List<Report> loadReports(Long consultId) {
        return reportMapper.selectList(new LambdaQueryWrapper<Report>()
                .eq(Report::getConsultId, consultId)
                .orderByAsc(Report::getCreatedAt));
    }

    /**
     * 预问诊摘要：只取患者发言，且仅使用问诊上关联的 sessionId，避免把历史/其他问诊的
     * 预问诊内容串进本次面诊。未关联预问诊 session 的问诊返回空串（不再回退到患者的
     * 最近一次预问诊，防止旧记录污染本次评估）。
     */
    private String buildPreConsultSummary(OnlineConsultRecord record) {
        if (record == null || record.getPatientId() == null) {
            return "";
        }
        String targetSession = record.getPreConsultSessionId();
        if (targetSession == null || targetSession.isBlank()) {
            return "";
        }
        List<PreConsult> rows = preConsultMapper.selectList(new LambdaQueryWrapper<PreConsult>()
                .eq(PreConsult::getPatientId, record.getPatientId())
                .eq(PreConsult::getSessionId, targetSession)
                .orderByAsc(PreConsult::getId));

        List<String> texts = new ArrayList<>();
        for (PreConsult p : rows) {
            if (!"PATIENT".equalsIgnoreCase(p.getSender()) || p.getContent() == null || p.getContent().isBlank()) {
                continue;
            }
            texts.add(p.getContent().trim());
            if (texts.size() >= MAX_PRE_CONSULT) {
                break;
            }
        }
        return String.join("；", texts);
    }

    /**
     * 历史病历摘要（最近 3 份草稿，每份截断）。
     */
    private String buildMedicalHistory(Long patientId) {
        if (patientId == null) {
            return "";
        }
        List<MedicalNote> notes = medicalNoteMapper.selectList(new LambdaQueryWrapper<MedicalNote>()
                .eq(MedicalNote::getPatientId, patientId)
                .orderByDesc(MedicalNote::getId)
                .last("LIMIT 3"));
        StringBuilder sb = new StringBuilder();
        for (MedicalNote n : notes) {
            String draft = n.getDraft() == null ? "" : n.getDraft().trim();
            if (draft.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append("· ").append(truncate(draft, 300));
        }
        return sb.toString();
    }

    /**
     * 给模型的最近对话（最多 20 条；每条截断）。
     */
    private String buildChatHistory(List<ConsultMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        List<ConsultMessage> tail = messages.size() > MAX_MESSAGES
                ? messages.subList(messages.size() - MAX_MESSAGES, messages.size()) : messages;
        StringBuilder sb = new StringBuilder();
        for (ConsultMessage m : tail) {
            String who = switch (m.getSender() == null ? "" : m.getSender()) {
                case "PATIENT" -> "患者";
                case "DOCTOR" -> "医生";
                default -> "系统";
            };
            String text = ("IMAGE".equalsIgnoreCase(m.getMessageType()) ? "[图片] " : "")
                    + (m.getContent() == null ? "" : m.getContent());
            sb.append(who).append("：").append(truncate(text, MAX_MSG_LEN)).append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 构造检索查询：科室 + 预问诊 + 最近对话，而不是把整段聊天直接丢给向量检索。
     */
    private String buildRagQuery(OnlineConsultRecord record, List<ConsultMessage> messages, String preConsultSummary) {
        StringBuilder sb = new StringBuilder();
        if (record.getDepartment() != null && !record.getDepartment().isBlank()) {
            sb.append("科室：").append(record.getDepartment()).append("。");
        }
        if (preConsultSummary != null && !preConsultSummary.isBlank()) {
            sb.append("预问诊：").append(truncate(preConsultSummary, 700)).append("。");
        }
        if (messages != null && !messages.isEmpty()) {
            sb.append("本次问诊：");
            int from = Math.max(0, messages.size() - 8);
            for (ConsultMessage m : messages.subList(from, messages.size())) {
                String who = "PATIENT".equalsIgnoreCase(m.getSender()) ? "患者" : "医生";
                String text = m.getContent() == null || m.getContent().isBlank() ? "[图片]" : m.getContent();
                sb.append(who).append("说").append(truncate(text, 200)).append("；");
            }
        }
        return sb.toString().trim();
    }

    /**
     * 构造检查项目候选检索查询：患者症状/对话 + 指南 RAG 中出现的检查术语。
     *
     * <p>例如患者只说“上腹隐痛、反酸”，指南片段中出现“胃镜、幽门螺杆菌检测”，
     * 这些术语会一起参与检查项目检索，避免只依赖患者原词而漏召回。</p>
     */
    private String buildItemSearchQuery(String ragQuery, List<ClinicalRagService.ClinicalMatch> ragMatches) {
        StringBuilder sb = new StringBuilder(ragQuery == null ? "" : ragQuery);
        if (ragMatches != null) {
            int limit = Math.min(3, ragMatches.size());
            for (int i = 0; i < limit; i++) {
                ClinicalRagService.ClinicalMatch m = ragMatches.get(i);
                sb.append("。指南：");
                if (m.documentName() != null) {
                    sb.append(m.documentName());
                }
                if (m.chunkTitle() != null && !m.chunkTitle().isBlank()) {
                    sb.append("·").append(m.chunkTitle());
                }
                sb.append("：").append(truncate(m.text(), 200));
            }
        }
        return truncate(sb.toString(), 2500);
    }

    private String buildDoctorInfo(Doctor doctor) {
        if (doctor == null) {
            return "（医生信息缺失）";
        }
        StringBuilder sb = new StringBuilder();
        appendIfPresent(sb, doctor.getRealName());
        appendIfPresent(sb, doctor.getDepartment());
        appendIfPresent(sb, doctor.getTitle());
        return sb.length() == 0 ? "（医生信息缺失）" : sb.toString();
    }

    private String buildPatientInfo(Patient patient) {
        if (patient == null) {
            return "（患者信息缺失）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(patient.getRealName() == null || patient.getRealName().isBlank() ? "姓名未知" : patient.getRealName());
        sb.append("，").append(patient.getGender() == null || patient.getGender().isBlank() ? "性别未知" : patient.getGender());
        int age = ageOf(patient.getIdCard());
        sb.append("，").append(age > 0 ? age + "岁" : "年龄未知");
        return sb.toString();
    }

    private int ageOf(String idCard) {
        if (idCard == null || idCard.length() < 14) {
            return 0;
        }
        try {
            LocalDate birth = LocalDate.parse(idCard.substring(6, 14), DateTimeFormatter.ofPattern("yyyyMMdd"));
            // 明显不合理的出生年份（如测试占位身份证 1111-11-11）不能当作真实年龄
            if (birth.isAfter(LocalDate.now()) || birth.getYear() < 1900) {
                return 0;
            }
            int years = Period.between(birth, LocalDate.now()).getYears();
            return years > 120 ? 0 : years;
        } catch (Exception e) {
            return 0;
        }
    }

    private String formatOrders(List<CheckOrder> orders) {
        if (orders == null || orders.isEmpty()) {
            return "（暂无检查申请单）";
        }
        StringBuilder sb = new StringBuilder();
        for (CheckOrder order : orders) {
            sb.append("申请单 #").append(order.getId())
                    .append(" 状态=").append(order.getStatus())
                    .append(" 项目=").append(parseItemNames(order.getItemIds()));
            if (order.getAiReason() != null && !order.getAiReason().isBlank()) {
                sb.append(" AI理由=").append(truncate(order.getAiReason(), 300));
            }
            if (order.getIssuedAt() != null) {
                sb.append(" 签发时间=").append(order.getIssuedAt());
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    private String parseItemNames(String itemIds) {
        if (itemIds == null || itemIds.isBlank()) {
            return "（无明细）";
        }
        try {
            JsonNode arr = objectMapper.readTree(itemIds);
            if (arr.isArray()) {
                List<String> names = new ArrayList<>();
                for (JsonNode n : arr) {
                    String name = n.path("itemName").asText("");
                    if (!name.isBlank()) {
                        names.add(name);
                    }
                }
                return names.isEmpty() ? "（无明细）" : String.join("、", names);
            }
        } catch (Exception ignored) {
            // 明细不是合法 JSON 时保留原文，便于医生判断
        }
        return truncate(itemIds, 300);
    }

    private String formatReports(List<Report> reports) {
        if (reports == null || reports.isEmpty()) {
            return "（暂无检查报告）";
        }
        StringBuilder sb = new StringBuilder();
        for (Report r : reports) {
            sb.append("报告 #").append(r.getId())
                    .append(" 申请单#").append(r.getCheckOrderId() == null ? "-" : r.getCheckOrderId())
                    .append(" 解读状态=").append(r.getAnalyzeStatus() == null ? "UNKNOWN" : r.getAnalyzeStatus());
            String text = r.getAnalyzeText();
            if (text == null || text.isBlank()) {
                sb.append(" 解读文本=（暂无）");
            } else {
                sb.append("\n解读文本：").append(truncate(text, MAX_REPORT_TEXT));
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 候选检查项目文本：模型只能从本次检索召回的候选中选 itemId。
     */
    private String formatCandidateItems(List<ItemCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return "（候选检查项目为空，禁止推荐任何检查）";
        }
        StringBuilder sb = new StringBuilder();
        for (ItemCandidate c : candidates) {
            sb.append("[itemId=").append(c.itemId()).append("] ").append(c.itemName())
                    .append("（").append(c.category()).append("/").append(c.execRoom())
                    .append("，参考价").append(priceText(c.referencePrice()))
                    .append("，检索分").append(String.format(Locale.ROOT, "%.2f", c.score())).append("）");
            if (c.scene() != null && !c.scene().isBlank()) {
                sb.append("：适用场景：").append(truncate(c.scene(), 180));
            }
            if (c.aliases() != null && !c.aliases().isBlank()) {
                sb.append("；别名：").append(truncate(c.aliases(), 120));
            }
            if (c.matchedKeywords() != null && !c.matchedKeywords().isEmpty()) {
                sb.append("；命中关键词：").append(String.join("、", c.matchedKeywords()));
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 把候选检索结果映射回 ACTIVE 检查目录项目；目录中已不存在的项目自动丢弃。
     */
    private List<CheckItem> resolveCandidateItems(List<ItemCandidate> hits, List<CheckItem> activeCatalog) {
        if (hits == null || hits.isEmpty() || activeCatalog == null || activeCatalog.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, CheckItem> activeById = new LinkedHashMap<>();
        for (CheckItem item : activeCatalog) {
            if (item.getId() != null) {
                activeById.put(item.getId(), item);
            }
        }
        List<CheckItem> out = new ArrayList<>();
        for (ItemCandidate hit : hits) {
            CheckItem item = activeById.get(hit.itemId());
            if (item != null) {
                out.add(item);
            }
        }
        return out;
    }

    /**
     * 候选项目审计快照（随 assessment.result_json 落库，便于追溯本次检索召回了什么）。
     */
    private List<CheckAssessmentResult.ItemCandidateInfo> toItemCandidateInfos(List<ItemCandidate> hits) {
        List<CheckAssessmentResult.ItemCandidateInfo> out = new ArrayList<>();
        if (hits == null) {
            return out;
        }
        for (ItemCandidate hit : hits) {
            CheckAssessmentResult.ItemCandidateInfo info = new CheckAssessmentResult.ItemCandidateInfo();
            info.setItemId(hit.itemId());
            info.setItemName(hit.itemName());
            info.setScore(hit.score());
            info.setVectorScore(hit.vectorScore());
            info.setKeywordScore(hit.keywordScore());
            info.setMatchedKeywords(hit.matchedKeywords() == null ? new ArrayList<>() : new ArrayList<>(hit.matchedKeywords()));
            out.add(info);
        }
        return out;
    }

    private String formatRagContext(List<ClinicalRagService.ClinicalMatch> matches) {
        if (matches == null || matches.isEmpty()) {
            return "（未检索到达到阈值的临床指南片段）";
        }
        StringBuilder sb = new StringBuilder();
        for (ClinicalRagService.ClinicalMatch m : matches) {
            sb.append("[").append(m.sourceId()).append("] ")
                    .append("《").append(m.documentName() == null ? "未知指南" : m.documentName()).append("》");
            if (m.chunkTitle() != null && !m.chunkTitle().isBlank()) {
                sb.append(" - ").append(m.chunkTitle());
            }
            sb.append("（相似度 ").append(String.format(Locale.ROOT, "%.2f", m.score())).append("）")
                    .append("\n内容：").append(m.text()).append("\n\n");
        }
        return sb.toString().trim();
    }

    private String buildPrompt(OnlineConsultRecord record, Patient patient, Doctor doctor,
                               List<ConsultMessage> messages, String preConsultSummary, String medicalHistory,
                               List<CheckOrder> orders, List<Report> reports, List<ItemCandidate> candidateHits,
                               List<ClinicalRagService.ClinicalMatch> ragMatches) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("doctorInfo", buildDoctorInfo(doctor));
        vars.put("patientInfo", buildPatientInfo(patient));
        vars.put("department", record.getDepartment() == null || record.getDepartment().isBlank()
                ? "（未知科室）" : record.getDepartment());
        vars.put("preConsultSummary", preConsultSummary == null || preConsultSummary.isBlank()
                ? "（无预问诊记录）" : preConsultSummary);
        vars.put("medicalHistory", medicalHistory == null || medicalHistory.isBlank()
                ? "（无历史病历）" : medicalHistory);
        vars.put("chatHistory", buildChatHistory(messages).isBlank()
                ? "（暂无对话）" : buildChatHistory(messages));
        vars.put("checkOrders", formatOrders(orders));
        vars.put("checkReports", formatReports(reports));
        vars.put("checkItemCandidates", formatCandidateItems(candidateHits));
        vars.put("ragContext", formatRagContext(ragMatches));
        vars.put("currentDate", LocalDate.now().toString());
        String prompt = promptTemplateLoader.render(PROMPT_CODE, vars);
        return prompt == null ? "" : prompt.trim();
    }

    // ===================== 模型输出解析与校验 =====================

    /**
     * 解析并规范化模型输出；任何来源不明/候选外的项目都会被移除或降级，不自动开单。
     */
    private CheckAssessmentResult parseAndNormalize(String llmOut, Long consultId,
                                                    List<CheckItem> candidateItems,
                                                    List<ClinicalRagService.ClinicalMatch> matches) {
        JsonNode root = parseJson(llmOut);
        if (root == null || !root.isObject()) {
            return fallbackResult(consultId, matches,
                    "模型输出不是有效 JSON 对象，未生成检查建议，请医生重试或人工判断");
        }
        CheckAssessmentResult result = baseResult(consultId, matches);
        List<String> warnings = new ArrayList<>();
        result.setWarnings(warnings);

        String rawStage = textOf(root, "stage").toUpperCase(Locale.ROOT);
        String stage = VALID_STAGES.contains(rawStage) ? rawStage : STAGE_MANUAL_REVIEW;
        if (!VALID_STAGES.contains(rawStage)) {
            warnings.add("模型返回了未知阶段，已降级为人工判断");
        }

        result.setRedFlags(limitStrings(readStringList(root.get("redFlags"), 20), MAX_LIST_ITEMS));
        result.setMissingInfo(limitStrings(readStringList(root.get("missingInfo"), 20), MAX_LIST_ITEMS));
        result.setHypotheses(parseHypotheses(root.get("hypotheses")));
        result.setPatientReplyDraft(limit(textOf(root, "patientReplyDraft"), 2000));
        result.setDoctorSummary(limit(textOf(root, "doctorSummary"), 2000));
        warnings.addAll(readStringList(root.get("warnings"), 10));

        // 推荐检查：目录校验 + 引用校验 + 去重
        Set<String> allowedSourceIds = new LinkedHashSet<>();
        if (matches != null) {
            for (ClinicalRagService.ClinicalMatch m : matches) {
                allowedSourceIds.add(m.sourceId());
            }
        }
        List<CheckAssessmentResult.RecommendedTest> tests = parseTests(root.get("recommendedTests"),
                candidateItems, allowedSourceIds, warnings);

        if (!STAGE_RECOMMEND_TESTS.equals(stage) && !STAGE_URGENT.equals(stage) && !tests.isEmpty()) {
            warnings.add("当前阶段不是检查建议阶段，已忽略模型返回的检查项目");
            tests.clear();
        }
        if (STAGE_RECOMMEND_TESTS.equals(stage) && tests.isEmpty()) {
            if (!result.getMissingInfo().isEmpty()) {
                stage = STAGE_ASK_MORE;
                warnings.add("模型未给出有效检查项目，已降级为继续追问");
            } else {
                stage = STAGE_MANUAL_REVIEW;
                warnings.add("模型未给出有效检查项目，已降级为人工判断");
            }
        }

        // 指南缺失：除 URGENT/ASK_MORE 外，不允许继续推荐检查或形成诊断
        if (matches == null || matches.isEmpty()) {
            warnings.add("未检索到达到阈值的临床指南片段，不作为检查或诊断依据");
            if (!STAGE_URGENT.equals(stage) && !STAGE_ASK_MORE.equals(stage)) {
                stage = STAGE_MANUAL_REVIEW;
                tests.clear();
            }
        }

        // 诊断/建议字段按阶段收敛；先清理模型写入的“需医生确认/建议医生结合…”等草稿元提示
        String diagnosisDraft = DiagnosisTextSanitizer.cleanDiagnosis(truncate(textOf(root, "diagnosisDraft"), 2000));
        String adviceDraft = DiagnosisTextSanitizer.cleanAdvice(truncate(textOf(root, "adviceDraft"), 2000));
        if (STAGE_READY_DIAGNOSIS.equals(stage)) {
            result.setDiagnosisDraft(diagnosisDraft);
            result.setAdviceDraft(adviceDraft);
            if (diagnosisDraft.isBlank()) {
                warnings.add("模型判定可初步诊断，但未给出诊断草稿，请医生核对");
            }
        } else if (STAGE_NO_TEST.equals(stage)) {
            result.setDiagnosisDraft("");
            result.setAdviceDraft(adviceDraft);
        } else {
            result.setDiagnosisDraft("");
            result.setAdviceDraft("");
        }

        result.setStage(stage);
        result.setRecommendedTests(tests);
        result.setWarnings(new ArrayList<>(new LinkedHashSet<>(warnings)));
        return result;
    }

    private List<CheckAssessmentResult.Hypothesis> parseHypotheses(JsonNode node) {
        List<CheckAssessmentResult.Hypothesis> list = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return list;
        }
        for (JsonNode h : node) {
            if (list.size() >= MAX_HYPOTHESES || !h.isObject()) {
                break;
            }
            String name = textOf(h, "name");
            if (name.isBlank()) {
                continue;
            }
            CheckAssessmentResult.Hypothesis hyp = new CheckAssessmentResult.Hypothesis();
            hyp.setName(limit(name, 200));
            hyp.setLikelihood(enumOrDefault(textOf(h, "likelihood"), VALID_LIKELIHOODS, "MEDIUM"));
            hyp.setSupporting(limitStrings(readStringList(h.get("supporting"), 10), 6));
            hyp.setAgainst(limitStrings(readStringList(h.get("against"), 10), 6));
            list.add(hyp);
        }
        return list;
    }

    private List<CheckAssessmentResult.RecommendedTest> parseTests(JsonNode node, List<CheckItem> candidateItems,
                                                                   Set<String> allowedSourceIds,
                                                                   List<String> warnings) {
        List<CheckAssessmentResult.RecommendedTest> list = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return list;
        }
        Set<Long> seen = new HashSet<>();
        for (JsonNode t : node) {
            if (list.size() >= MAX_TESTS || !t.isObject()) {
                break;
            }
            CheckItem item = resolveCatalogItem(t, candidateItems);
            if (item == null) {
                warnings.add("已忽略不在本次候选检查项目中的项目：" + itemLabel(t));
                continue;
            }
            if (!seen.add(item.getId())) {
                continue;
            }
            List<String> sourceIds = normalizeSourceIds(t.get("sourceIds"), allowedSourceIds);
            if (sourceIds.isEmpty()) {
                warnings.add("已移除缺少有效指南依据的检查建议：" + item.getItemName());
                continue;
            }
            CheckAssessmentResult.RecommendedTest rec = new CheckAssessmentResult.RecommendedTest();
            rec.setItemId(item.getId());
            rec.setItemName(item.getItemName());
            rec.setCategory(item.getCategory());
            rec.setExecRoom(item.getExecRoom());
            rec.setReferencePrice(item.getReferencePrice());
            rec.setPriority(enumOrDefault(textOf(t, "priority"), VALID_PRIORITIES, "ROUTINE"));
            rec.setPurpose(limit(textOf(t, "purpose"), 500));
            rec.setTargetHypotheses(limitStrings(readStringList(t.get("targetHypotheses"), 6), 6));
            rec.setExpectedImpact(limit(textOf(t, "expectedImpact"), 500));
            rec.setEvidenceLevel(enumOrDefault(textOf(t, "evidenceLevel"), VALID_EVIDENCE_LEVELS,
                    "GUIDELINE_INFERENCE"));
            rec.setSourceIds(sourceIds);
            list.add(rec);
        }
        return list;
    }

    /**
     * 按 itemId 优先、itemName 兜底匹配本次候选检查项目；匹配不到返回 null。
     */
    private CheckItem resolveCatalogItem(JsonNode testNode, List<CheckItem> catalog) {
        if (catalog == null || catalog.isEmpty() || testNode == null) {
            return null;
        }
        Long id = longValue(testNode.get("itemId"));
        if (id != null) {
            for (CheckItem item : catalog) {
                if (item.getId() != null && item.getId().equals(id)) {
                    return item;
                }
            }
        }
        String name = textOf(testNode, "itemName").trim();
        if (!name.isBlank()) {
            for (CheckItem item : catalog) {
                if (item.getItemName() != null && item.getItemName().trim().equals(name)) {
                    return item;
                }
            }
        }
        return null;
    }

    private String itemLabel(JsonNode node) {
        String name = textOf(node, "itemName");
        if (!name.isBlank()) {
            return truncate(name, 80);
        }
        Long id = longValue(node.get("itemId"));
        return id == null ? "（未命名项目）" : "itemId=" + id;
    }

    private List<String> normalizeSourceIds(JsonNode node, Set<String> allowed) {
        List<String> out = new ArrayList<>();
        if (allowed == null || allowed.isEmpty() || node == null) {
            return out;
        }
        List<String> rawList = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode n : node) {
                if (n != null && !n.isNull()) {
                    rawList.add(n.asText(""));
                }
            }
        } else if (node.isTextual()) {
            rawList.add(node.asText(""));
        }
        for (String raw : rawList) {
            if (raw == null) {
                continue;
            }
            for (String part : raw.split("[,，、\\s]+")) {
                String s = part.trim();
                if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
                    s = s.substring(1, s.length() - 1).trim();
                }
                s = s.toUpperCase(Locale.ROOT);
                String sourceId = null;
                if (s.startsWith("GUIDE-")) {
                    sourceId = s;
                } else if (s.matches("\\d+")) {
                    sourceId = "GUIDE-" + s;
                }
                if (sourceId != null && allowed.contains(sourceId) && !out.contains(sourceId)) {
                    out.add(sourceId);
                }
            }
        }
        return out;
    }

    private CheckAssessmentResult baseResult(Long consultId, List<ClinicalRagService.ClinicalMatch> matches) {
        CheckAssessmentResult result = new CheckAssessmentResult();
        result.setConsultId(consultId);
        result.setGuidelineAvailable(matches != null && !matches.isEmpty());
        List<CheckAssessmentResult.GuidelineSource> sources = new ArrayList<>();
        if (matches != null) {
            for (ClinicalRagService.ClinicalMatch m : matches) {
                CheckAssessmentResult.GuidelineSource s = new CheckAssessmentResult.GuidelineSource();
                s.setSourceId(m.sourceId());
                s.setDocumentId(m.documentId());
                s.setChunkId(m.chunkId());
                s.setDocumentName(m.documentName());
                s.setChunkTitle(m.chunkTitle());
                s.setScore(Math.round(m.score() * 10000.0) / 10000.0);
                s.setText(m.text());
                sources.add(s);
            }
        }
        result.setSources(sources);
        return result;
    }

    private CheckAssessmentResult fallbackResult(Long consultId, List<ClinicalRagService.ClinicalMatch> matches,
                                                 String warning) {
        CheckAssessmentResult result = baseResult(consultId, matches);
        result.setStage(STAGE_MANUAL_REVIEW);
        result.setPatientReplyDraft("");
        result.setDoctorSummary("模型评估暂不可用，请医生结合病历与临床指南人工判断。");
        List<String> warnings = new ArrayList<>();
        warnings.add(warning);
        if (matches == null || matches.isEmpty()) {
            warnings.add("未检索到达到阈值的临床指南片段");
        }
        result.setWarnings(warnings);
        return result;
    }

    private CheckAssessmentResult mockResult(Long consultId, List<ClinicalRagService.ClinicalMatch> matches) {
        CheckAssessmentResult result = baseResult(consultId, matches);
        result.setStage(STAGE_ASK_MORE);
        result.setMissingInfo(List.of("症状持续时间与变化", "体温及伴随症状", "既往史、用药与过敏史"));
        result.setPatientReplyDraft("为了更准确地判断您的病情，请您补充一下症状持续多久、有没有发热等伴随症状，以及既往病史和用药过敏情况。");
        result.setDoctorSummary("当前为 mock 模式，未调用真实模型，仅返回追问占位结果。");
        List<String> warnings = new ArrayList<>();
        warnings.add("mock 模式未调用真实模型，结果仅用于链路占位");
        if (matches == null || matches.isEmpty()) {
            warnings.add("未检索到达到阈值的临床指南片段");
        }
        result.setWarnings(warnings);
        return result;
    }

    // ===================== 通用工具 =====================

    private JsonNode parseJson(String llmOut) {
        if (llmOut == null || llmOut.isBlank()) {
            return null;
        }
        try {
            String text = llmOut.trim();
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return null;
            }
            return objectMapper.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            log.warn("[检查评估] 模型输出 JSON 解析失败：{}", e.getMessage());
            return null;
        }
    }

    private String textOf(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? "" : v.asText("").trim();
    }

    private List<String> readStringList(JsonNode node, int max) {
        List<String> list = new ArrayList<>();
        if (node == null || node.isNull()) {
            return list;
        }
        if (node.isArray()) {
            for (JsonNode n : node) {
                if (n == null || n.isNull()) {
                    continue;
                }
                String s = n.isTextual() ? n.asText() : n.toString();
                s = s == null ? "" : s.trim();
                if (!s.isBlank()) {
                    list.add(s);
                }
                if (list.size() >= max) {
                    break;
                }
            }
        } else if (node.isTextual()) {
            String s = node.asText("").trim();
            if (!s.isBlank()) {
                list.add(s);
            }
        }
        return list;
    }

    private List<String> limitStrings(List<String> list, int max) {
        if (list == null || list.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        for (String s : list) {
            if (s == null || s.isBlank()) {
                continue;
            }
            String t = truncate(s.trim(), 400);
            if (!out.contains(t)) {
                out.add(t);
            }
            if (out.size() >= max) {
                break;
            }
        }
        return out;
    }

    private String enumOrDefault(String raw, Set<String> allowed, String defaultValue) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return allowed.contains(value) ? value : defaultValue;
    }

    private Long longValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            if (node.isNumber()) {
                return node.asLong();
            }
            if (node.isTextual()) {
                String s = node.asText("").trim();
                return s.isEmpty() ? null : Long.parseLong(s);
            }
        } catch (Exception ignored) {
            // 非数字 ID 忽略，走 itemName 兜底
        }
        return null;
    }

    private String priceText(BigDecimal price) {
        return price == null ? "未知" : price.stripTrailingZeros().toPlainString();
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        String s = text.trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private String limit(String text, int max) {
        return text == null ? "" : truncate(text, max);
    }

    private void appendIfPresent(StringBuilder sb, String value) {
        if (value != null && !value.isBlank()) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append(value);
        }
    }
}
