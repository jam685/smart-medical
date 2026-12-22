package com.hospital.smartmedical.module.ai.agent.tool;

import com.hospital.smartmedical.module.ai.agent.enums.UserRole;
import com.hospital.smartmedical.module.ai.agent.state.MedicalGraphState;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * AI 工具注册表（tool calling 第一步验证：仅开放只读工具）。
 *
 * <p>当前只注册 {@code query_progress} 一个只读工具，用于验证模型能否自主、正确地
 * 选择工具并给出合法参数。写操作（挂号）暂不开放给模型，仍走原有的「意图识别 + 代码分派」。</p>
 *
 * <p><b>安全边界</b>：工具只对「数字医生小林客服会话」开放；预问诊会话不注册该工具
 * （与 {@code MedicalGraphBuilder.intentAllowed} 的能力隔离规则保持一致）。
 * 患者身份由登录态（JWT）决定，工具内部不读取模型传入的任何患者标识，避免越权查询。</p>
 */
@Slf4j
@Component
public class AiToolRegistry {

    /** 就诊进度查询工具名 */
    public static final String TOOL_QUERY_PROGRESS = "query_progress";

    /** 科室知识库检索工具名（预问诊：模型自主决定是否调用） */
    public static final String TOOL_SEARCH_DEPARTMENT = "search_department_knowledge";

    /**
     * 按会话能力返回可用工具定义。
     *
     * @param g 图状态（取会话类型与角色）
     * @return 可用工具列表（预问诊会话返回空 → 调用方回退原链路）
     */
    public List<ToolSpecification> toolsFor(MedicalGraphState g) {
        if (g == null || !g.isAssistantSession()) {
            return List.of();
        }
        return List.of(ToolSpecification.builder()
                .name(TOOL_QUERY_PROGRESS)
                .description("查询当前登录患者本人的就诊进度，返回挂号状态、当前节点与下一步操作。"
                        + "仅当用户在询问自己的就诊/候诊/挂号进度时调用；"
                        + "询问挂号流程、所需材料、费用、科室介绍等知识性问题时不要调用。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("timeRange", "可选的时间范围描述，如 今天 / 本周 / 2026-12；不确定时留空")
                        .build())
                .build());
    }

    /**
     * 预问诊科室检索工具：由模型自主决定是否调用，用于从知识库获取科室/医生推荐依据。
     *
     * <p>仅患者端预问诊会话（非数字医生客服会话）开放；医生端与客服会话不注册。</p>
     *
     * @param g 图状态（取会话类型与角色）
     * @return 工具定义列表（不可用时返回空）
     */
    public List<ToolSpecification> departmentToolsFor(MedicalGraphState g) {
        if (g == null || g.isAssistantSession() || g.getRole() == UserRole.DOCTOR) {
            return List.of();
        }
        return List.of(ToolSpecification.builder()
                .name(TOOL_SEARCH_DEPARTMENT)
                .description("检索医院科室介绍知识库，返回与患者症状最相关的科室与可挂号医生。"
                        + "当患者描述症状、询问应该挂哪个科室、或需要科室/医生推荐时调用；"
                        + "单纯问候、闲聊、追问已答信息时不要调用。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("query", "用于语义检索的症状描述或科室诉求，如：持续情绪低落、失眠三周")
                        .build())
                .build());
    }

    /**
     * 工具调用白名单校验（模型可能返回未注册或越权的工具名）。
     *
     * @param toolName 模型请求调用的工具名
     * @param g        图状态
     * @return true=允许执行
     */
    public boolean isAllowed(String toolName, MedicalGraphState g) {
        if (TOOL_SEARCH_DEPARTMENT.equals(toolName)) {
            // 预问诊检索工具：仅患者端非客服会话可用
            return g != null && !g.isAssistantSession() && g.getRole() != UserRole.DOCTOR;
        }
        return TOOL_QUERY_PROGRESS.equals(toolName) && g != null && g.isAssistantSession();
    }
}
