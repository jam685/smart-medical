package com.hospital.smartmedical.module.ai.agent.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.module.ai.agent.enums.ConsultStage;
import com.hospital.smartmedical.module.ai.agent.enums.ReplySource;
import com.hospital.smartmedical.module.ai.agent.llm.LlmClientService;
import com.hospital.smartmedical.module.ai.agent.llm.PromptTemplateLoader;
import com.hospital.smartmedical.module.ai.agent.rag.DoctorRagService;
import com.hospital.smartmedical.module.ai.agent.state.ChatMessage;
import com.hospital.smartmedical.module.ai.agent.state.MedicalGraphState;
import com.hospital.smartmedical.module.ai.agent.stream.StreamTokenRegistry;
import com.hospital.smartmedical.module.ai.agent.tool.AiToolRegistry;
import com.hospital.smartmedical.module.doctor.entity.Doctor;
import dev.langchain4j.agent.tool.ToolSpecification;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 患者对话 Agent 节点（patientDialogAgentNode）。
 *
 * <p>仅 PRE_CONSULT 阶段可用：引导患者描述症状、解析图片、汇总症状摘要、推荐科室；
 * 只做预问诊交互，不处理业务查询（业务查询由 businessAgentNode 承担）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PatientDialogAgentNode implements NodeAction<AgentState> {

    private final LlmClientService llmClientService;
    private final PromptTemplateLoader promptTemplateLoader;
    private final DoctorRagService doctorRagService;
    private final AiToolRegistry aiToolRegistry;
    private final ObjectMapper objectMapper;

    /** 触发模型压缩的未压缩消息条数（约 2 轮） */
    private static final int SUMMARY_COMPRESS_BATCH = 4;

    /** 保留最近多少条消息不压缩（原文注入提示词） */
    private static final int SUMMARY_KEEP_RECENT = 6;

    /** 时间格式化 */
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 判断是否为本次会话的首轮对话（仅患者一条消息、尚无 AI 回复）。
     *
     * <p>首轮时提示词注入开场白要求（问候患者），非首轮直接承接上文回复。</p>
     *
     * @param history 对话历史（含刚追加的本次用户消息）
     * @return true=首轮
     */
    private boolean isFirstRound(List<ChatMessage> history) {
        if (history == null) {
            return false;
        }
        // 对话历史中只有本次用户消息（首条 PATIENT 消息、无任何 AI 回复）视为首轮
        if (history.size() != 1) {
            return false;
        }
        ChatMessage first = history.get(0);
        return first != null && !"AI".equals(first.getSender());
    }

    /**
     * 组装本轮 RAG 病情检索上下文文本（最新症状描述 + 已收集症状摘要）。
     *
     * @param g 图状态
     * @return 检索上下文文本（不可用/无可检索内容时返回空串）
     */
    private String buildRagContext(MedicalGraphState g) {
        StringBuilder query = new StringBuilder();
        if (g.getSymptomSummary() != null && !g.getSymptomSummary().isBlank()) {
            query.append(g.getSymptomSummary()).append(" ");
        }
        String text = g.getLastUserText();
        if (text != null && !text.isBlank()) {
            query.append(text);
        }
        if (query.length() == 0) {
            return "";
        }
        // 语义检索知识库，最多取 5 条相关科室医生
        return doctorRagService.buildRagContext(query.toString().trim(), 2);
    }

    /**
     * 节点执行：生成症状摘要 + 科室推荐 + 引导回复草稿。
     *
     * @param state 图状态（含 graph 键的 MedicalGraphState）
     * @return 更新后的 graph 状态（Map 单键返回）
     */
    @Override
    public Map<String, Object> apply(AgentState state) {
        MedicalGraphState g = state.<MedicalGraphState>value("graph")
                .orElseThrow(() -> new IllegalStateException("缺少 graph 状态"));
        // 阶段门禁：仅 PRE_CONSULT 允许进入本节点
        if (g.getCurrentStage() != ConsultStage.PRE_CONSULT) {
            g.setErrorMsg("patientDialogAgentNode 仅允许 PRE_CONSULT 阶段调用（当前阶段：" + g.getCurrentStage() + "）");
            log.warn("阶段门禁拦截：{}", g.getErrorMsg());
            return Map.of("graph", g);
        }
        try {
            String lastText = g.getLastUserText() == null ? "" : g.getLastUserText();
            // 对话记忆压缩：未压缩的历史消息达到阈值时，由模型滚动归纳为诊断摘要（替代无限原话拼接）
            compressHistoryIfNeeded(g);
            // 最近对话历史（患者/AI 实际往来，注入提示词让模型知道已问过什么、患者已回答过什么，避免重复提问）
            String history = buildHistory(g.getChatHistory());
            String imageList = (g.getImageUrls() == null || g.getImageUrls().isEmpty())
                    ? "无" : String.join("、", g.getImageUrls());
            // 首轮开场白指令：仅新会话第一条患者消息时要求问候，非首轮直接承接上文
            boolean firstRound = isFirstRound(g.getChatHistory());
            String greeting = firstRound
                    ? "这是本次对话的开场。请先用自然亲切的语气问候患者并自我介绍，"
                            + "例如：你好，我是预问诊AI助手，很高兴为您服务。请问今天有什么可以帮您？"
                            + "（仅开场使用，后续对话不必重复问候）"
                    : "（非开场轮次，直接承接上文回复，不要重复问候与自我介绍）";
            // 每轮科室/医生知识检索：优先由模型自主调用检索工具，模型未调用时回退代码检索
            KnowledgeHit hit = retrieveKnowledge(g, lastText);
            String ragContext = hit.context();
            // 患者基本情况档案（姓名/性别/年龄），Agent 跨轮记忆用
            String profile = g.getPatientProfile() == null ? "" : g.getPatientProfile();
            // 提示词外置模板（真实模式发送给大模型，mock 模式由 LlmClientService 本地规则回复）
            String system = promptTemplateLoader.render("patient-dialog",
                    Map.of("symptom", lastText,
                            "summary", g.getSymptomSummary() == null ? "" : g.getSymptomSummary(),
                            "history", history,
                            "imageList", imageList,
                            "profile", profile,
                            "ragContext", ragContext,
                            "greeting", greeting));
            // 1) 症状摘要更新 + 科室推荐：
            //    推荐科室优先取知识库检索命中结果（模型自主检索 / 代码兜底检索），无命中再用关键词规则；
            //    若已有推荐科室且本轮检索未命中新科室，保留原推荐（避免跨轮被检索噪声覆盖）
            g.setSymptomSummary(llmClientService.summarizeSymptoms(g.getSymptomSummary(), lastText));
            String hitDept = hit.department();
            if (hitDept != null || g.getSuggestDept() == null || g.getSuggestDept().isBlank()) {
                g.setSuggestDept(hitDept != null ? hitDept : llmClientService.suggestDepartment(lastText));
            }
            // 2) 生成患者引导回复草稿（流式请求走增量推送，消除加载等待阶段；节点线程从注册表取回调）
            java.util.function.Consumer<String> onToken = StreamTokenRegistry.get(g.getSessionId());
            String reply;
            if (onToken != null) {
                reply = llmClientService.chatStreaming(system, lastText, g.getImageUrls(), onToken);
            } else {
                reply = llmClientService.chatWithImages(system, lastText, g.getImageUrls());
            }
            g.setReplyDraft(reply);
            g.setReply(reply);
            // 标记来源：预问诊回复带症状上下文，不参与语义缓存
            g.setReplySource(ReplySource.PATIENT_DIALOG);
            // 3) 本轮产生症状摘要草稿（saveDraftAuditNode 落库 + 审计）
            g.setHasNewDraft(true);
            g.setDraftType("SYMPTOM_SUMMARY");
            // 4) 追加 AI 消息到对话历史
            g.getChatHistory().add(new ChatMessage("AI", "TEXT", reply, null, LocalDateTime.now().format(TIME_FMT)));
            // 5) 清空本次图片（已消费进上下文）
            g.setImageUrls(new ArrayList<>());
        } catch (Exception e) {
            log.error("患者对话节点执行失败：{}", e.getMessage(), e);
            g.setErrorMsg("患者对话节点执行失败：" + e.getMessage());
            g.setAuditInfo("PATIENT_DIALOG_ERROR");
            g.setReply("抱歉，暂时无法回复，请稍后再试。");
        }
        return Map.of("graph", g);
    }

    /**
     * 从对话历史提取最近几轮患者与 AI 的往来文本，注入提示词供模型参考。
     * 对话历史已包含本次用户消息（AiAgentService 先追加再走图），模型据此避免重复提问已答信息。
     *
     * @param history 完整对话历史
     * @return 最近 6 条格式化为 "患者：xxx / AI：xxx" 的文本；无记录返回"（暂无）"
     */
    private String buildHistory(List<ChatMessage> history) {
        if (history == null || history.isEmpty()) {
            return "（暂无）";
        }
        List<ChatMessage> recent = history.size() > 6 ? history.subList(history.size() - 6, history.size()) : history;
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : recent) {
            String sender = "AI".equals(m.getSender()) ? "AI" : "患者";
            String content = m.getContent() == null || m.getContent().isBlank() ? "（图片）" : m.getContent();
            sb.append(sender).append("：").append(content).append("\n");
        }
        return sb.toString();
    }

    /**
     * 知识库检索结果（注入提示词的上下文文本 + 命中的首个科室）。
     *
     * @param context    供提示词 {ragContext} 使用的文本
     * @param department 命中医生所属科室（无命中为 null）
     */
    private record KnowledgeHit(String context, String department) {
    }

    /**
     * 科室/医生知识检索：优先由模型自主调用检索工具（tool calling），
     * 模型未调用或调用失败时回退为代码直接检索（原链路，保证可用性）。
     *
     * @param g        图状态
     * @param lastText 患者最新消息
     * @return 检索结果（上下文文本 + 命中科室）
     */
    private KnowledgeHit retrieveKnowledge(MedicalGraphState g, String lastText) {
        List<ToolSpecification> tools = aiToolRegistry.departmentToolsFor(g);
        if (!tools.isEmpty() && !llmClientService.isMockMode()) {
            try {
                var resp = llmClientService.chatWithTools(
                        "你是预问诊助手的知识库检索规划器。若患者最新消息在描述症状、询问该挂哪个科室或需要科室/医生推荐，"
                                + "请调用工具 " + AiToolRegistry.TOOL_SEARCH_DEPARTMENT
                                + "，query 填写患者的症状与诉求；否则不要调用任何工具。",
                        lastText, tools);
                var ai = resp == null ? null : resp.aiMessage();
                if (ai != null && ai.hasToolExecutionRequests()) {
                    for (var req : ai.toolExecutionRequests()) {
                        if (!aiToolRegistry.isAllowed(req.name(), g)) {
                            continue;
                        }
                        String query = parseToolQuery(req.arguments());
                        if (query == null || query.isBlank()) {
                            query = lastText;
                        }
                        // 把已收集的症状摘要并入检索 query：模型自拟的 query 可能只包含本轮新信息
                        // （如仅"两周"），丢失症状主体导致语义漂移；摘要能锚定病情主体
                        if (g.getSymptomSummary() != null && !g.getSymptomSummary().isBlank()) {
                            query = g.getSymptomSummary() + " " + query;
                        }
                        List<DoctorRagService.DoctorMatch> matches = doctorRagService.recommend(query, 5);
                        if (!matches.isEmpty()) {
                            String dept = matches.get(0).doctor().getDepartment();
                            log.info("模型自主检索知识库：query={}，命中医生数={}，首推科室={}", query, matches.size(), dept);
                            return new KnowledgeHit(formatMatches(matches), dept);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("模型检索工具调用失败，回退代码检索：{}", e.getMessage());
            }
        }
        // 回退：代码直接检索（原逻辑），科室由关键词规则兜底
        return new KnowledgeHit(buildRagContext(g), null);
    }

    /**
     * 解析工具调用参数中的检索 query（模型输出 JSON，字段名为 query）。
     *
     * @param argumentsJson 工具调用参数 JSON
     * @return 检索文本；解析失败返回 null
     */
    private String parseToolQuery(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(argumentsJson).path("query").asText(null);
        } catch (Exception e) {
            log.warn("检索工具参数解析失败：{}", argumentsJson);
            return null;
        }
    }

    /**
     * 把知识库命中的医生列表格式化为提示词上下文文本。
     *
     * @param matches 医生检索结果
     * @return 形如「知识库检索到的相关科室医生：· 呼吸科 张医生（主治医师）：擅长…」
     */
    private String formatMatches(List<DoctorRagService.DoctorMatch> matches) {
        StringBuilder sb = new StringBuilder("知识库检索到的相关科室医生：");
        for (DoctorRagService.DoctorMatch match : matches) {
            Doctor d = match.doctor();
            sb.append("\n· ").append(d.getDepartment()).append(" ").append(d.getRealName())
                    .append("（").append(d.getTitle() == null || d.getTitle().isBlank() ? "医生" : d.getTitle())
                    .append("）：");
            String bio = d.getBio();
            if (bio == null || bio.isBlank()) {
                sb.append("暂未维护擅长领域介绍");
            } else {
                sb.append(bio.length() > 50 ? bio.substring(0, 50) + "…" : bio);
            }
        }
        return sb.toString();
    }

    /**
     * 对话记忆压缩：未压缩的历史消息达到阈值时，调用大模型把「已有诊断摘要 + 待压缩对话」
     * 滚动归纳为新的诊断摘要，并推进压缩游标。
     *
     * <p>最近 6 条消息保留原文（注入提示词），更早的消息不再以原话进入上下文，
     * 由模型生成的摘要承载关键信息，避免 prompt 随轮次无限增长。</p>
     *
     * @param g 图状态（读写 symptomSummary / summaryCursor）
     */
    private void compressHistoryIfNeeded(MedicalGraphState g) {
        List<ChatMessage> history = g.getChatHistory();
        if (history == null || history.isEmpty() || llmClientService.isMockMode()) {
            return;
        }
        int cursor = Math.max(0, g.getSummaryCursor());
        // 只压缩已滑出最近窗口的消息，窗口内保留原文
        int end = history.size() - SUMMARY_KEEP_RECENT;
        if (end - cursor < SUMMARY_COMPRESS_BATCH) {
            return;
        }
        StringBuilder dialog = new StringBuilder();
        for (int i = cursor; i < end; i++) {
            ChatMessage m = history.get(i);
            dialog.append("AI".equals(m.getSender()) ? "AI：" : "患者：")
                    .append(m.getContent() == null || m.getContent().isBlank() ? "（图片）" : m.getContent())
                    .append("\n");
        }
        try {
            String summary = llmClientService.summarizeConversation(g.getSymptomSummary(), dialog.toString());
            if (summary != null) {
                g.setSymptomSummary(summary);
                g.setSummaryCursor(end);
                log.info("对话记忆压缩完成：压缩消息区间=[{}, {})，摘要长度={}", cursor, end, summary.length());
            }
        } catch (Exception e) {
            log.warn("对话记忆压缩失败，保留原摘要：{}", e.getMessage());
        }
    }
}
