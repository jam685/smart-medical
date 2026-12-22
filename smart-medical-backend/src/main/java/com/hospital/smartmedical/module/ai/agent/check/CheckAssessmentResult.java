package com.hospital.smartmedical.module.ai.agent.check;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 检查需求评估（assess）结构化结果。
 *
 * <p>这是给医生端使用的“判断层”输出，不直接面向患者，也不会自动开立申请单或发送消息。
 * 模型输出经后端按院内检查目录与指南引用校验后再通过本对象返回。</p>
 */
@Data
public class CheckAssessmentResult {

    /** 问诊记录 ID */
    private Long consultId;

    /** 本次评估落库后的记录 ID（未落库时为空）；医生确认签发申请单时引用 */
    private Long assessmentId;

    /** 阶段：ASK_MORE / RECOMMEND_TESTS / NO_TEST / AWAIT_REPORT / READY_DIAGNOSIS / URGENT / MANUAL_REVIEW */
    private String stage;

    /** 危险信号（红旗症状） */
    private List<String> redFlags = new ArrayList<>();

    /** 鉴别假设 */
    private List<Hypothesis> hypotheses = new ArrayList<>();

    /** 仍缺失的关键信息 */
    private List<String> missingInfo = new ArrayList<>();

    /** 本轮建议检查（仅 stage=RECOMMEND_TESTS 或 URGENT 时允许非空） */
    private List<RecommendedTest> recommendedTests = new ArrayList<>();

    /** 初步诊断草稿（仅 READY_DIAGNOSIS 时非空，待医生确认） */
    private String diagnosisDraft = "";

    /** 处置/护理建议草稿（仅 READY_DIAGNOSIS 时非空，待医生确认） */
    private String adviceDraft = "";

    /** 给患者的回复草稿（由医生审核后再发送） */
    private String patientReplyDraft = "";

    /** 给医生的判断说明 */
    private String doctorSummary = "";

    /** 系统/模型提示（依据不足、项目被移除、指南缺失等） */
    private List<String> warnings = new ArrayList<>();

    /** 本次检索命中的临床指南来源（含可追溯编号与原文） */
    private List<GuidelineSource> sources = new ArrayList<>();

    /** 本次检查项目检索召回的候选项目（模型只能从这些候选中选择；用于审计与追溯） */
    private List<ItemCandidateInfo> itemCandidates = new ArrayList<>();

    /** 是否检索到达到阈值的临床指南片段 */
    private boolean guidelineAvailable;

    /** 评估生成时间 */
    private String assessedAt;

    /** 鉴别的诊断假设 */
    @Data
    public static class Hypothesis {
        private String name;
        private String likelihood;
        private List<String> supporting = new ArrayList<>();
        private List<String> against = new ArrayList<>();
    }

    /** 建议的检查项目（已按院内目录回填名称、科室和价格） */
    @Data
    public static class RecommendedTest {
        private Long itemId;
        private String itemName;
        private String category;
        private String execRoom;
        private BigDecimal referencePrice;
        private String priority;
        private String purpose;
        private List<String> targetHypotheses = new ArrayList<>();
        private String expectedImpact;
        /** GUIDELINE_DIRECT / GUIDELINE_INFERENCE */
        private String evidenceLevel;
        /** 引用来源编号，如 GUIDE-13 */
        private List<String> sourceIds = new ArrayList<>();
    }

    /** 检查项目检索候选（候选来自 sm_check_item ACTIVE，并由检查项目检索服务按相关度召回） */
    @Data
    public static class ItemCandidateInfo {
        private Long itemId;
        private String itemName;
        private double score;
        private double vectorScore;
        private double keywordScore;
        private List<String> matchedKeywords = new ArrayList<>();
    }

    /** 指南来源 */
    @Data
    public static class GuidelineSource {
        private String sourceId;
        private Long documentId;
        private Long chunkId;
        private String documentName;
        private String chunkTitle;
        private double score;
        private String text;
    }
}
