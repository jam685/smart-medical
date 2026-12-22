package com.hospital.smartmedical.module.ai.controller;

import com.hospital.smartmedical.common.enums.Role;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.common.result.Result;
import com.hospital.smartmedical.module.ai.agent.check.CheckAssessmentIssueRequest;
import com.hospital.smartmedical.module.ai.agent.check.CheckAssessmentOrderService;
import com.hospital.smartmedical.module.ai.agent.check.CheckAssessmentResult;
import com.hospital.smartmedical.module.ai.agent.check.CheckAssessmentService;
import com.hospital.smartmedical.module.ai.agent.check.CheckAssessmentState;
import com.hospital.smartmedical.module.ai.agent.check.CheckAssessmentStateService;
import com.hospital.smartmedical.module.ai.agent.check.CheckFlowService;
import com.hospital.smartmedical.module.ai.agent.check.CheckItem;
import com.hospital.smartmedical.module.ai.agent.check.CheckOrder;
import com.hospital.smartmedical.module.ai.agent.check.DiagnosisConfirmRequest;
import com.hospital.smartmedical.module.ai.agent.check.DiagnosisConfirmation;
import com.hospital.smartmedical.module.ai.agent.check.DiagnosisConfirmationService;
import com.hospital.smartmedical.module.ai.agent.check.ReplyDraftSaveRequest;
import com.hospital.smartmedical.module.ai.agent.rag.CheckItemRagService;
import com.hospital.smartmedical.module.report.entity.Report;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * 检查闭环接口（/ai/check-flow）：
 * 医生端检查需求评估（assess）、申请单签发/驳回/查询、报告上传与解读确认。
 * 患者发消息已不再自动生成申请单；assess 只返回医生审核用的结构化建议。
 *
 * <p>鉴权：评估、签发、驳回仅接诊医生本人；列表查询需为问诊双方（患者/医生）。</p>
 */
@RestController
@RequestMapping("/ai/check-flow")
@RequiredArgsConstructor
public class CheckFlowController {

    private final CheckFlowService checkFlowService;

    private final CheckAssessmentService checkAssessmentService;

    private final CheckAssessmentStateService checkAssessmentStateService;

    private final CheckAssessmentOrderService checkAssessmentOrderService;

    private final DiagnosisConfirmationService diagnosisConfirmationService;

    private final CheckItemRagService checkItemRagService;

    /**
     * 检查项目知识库检索（候选召回）。
     *
     * <p>供检查评估候选检索及后续医生手动搜索项目使用；只返回 ACTIVE 项目。
     * 当前阶段仅提供只读检索接口，不改变现有评估/开单逻辑。</p>
     */
    @GetMapping("/items/search")
    public Result<List<CheckItemRagService.ItemCandidate>> searchCheckItems(
            @RequestParam("q") String q,
            @RequestParam(value = "topK", defaultValue = "20") int topK,
            @RequestParam(value = "minScore", defaultValue = "0") double minScore,
            HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (userId == null || (role != Role.DOCTOR && role != Role.ADMIN)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkItemRagService.search(q, topK, minScore));
    }

    /**
     * 检查项目检索索引状态（用于验证缓存/索引是否就绪）。
     */
    @GetMapping("/items/index-status")
    public Result<CheckItemRagService.IndexStatus> checkItemIndexStatus(HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (userId == null || (role != Role.DOCTOR && role != Role.ADMIN)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkItemRagService.status());
    }

    /**
     * 供医生「手动补选」使用的 ACTIVE 检查项目列表/搜索（非候选检索）。
     *
     * <p>仅在 RECOMMEND_TESTS 阶段、且评估已有推荐项时由前端展示补选入口；
     * 最终签发仍由 CheckAssessmentOrderService 校验阶段、ACTIVE 状态与推荐项。</p>
     */
    @GetMapping("/items/options")
    public Result<List<CheckItem>> checkItemOptions(
            @RequestParam(value = "q", required = false) String q,
            HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (userId == null || (role != Role.DOCTOR && role != Role.ADMIN)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkItemRagService.listActiveCheckItems(q));
    }

    /**
     * 医生签发检查申请单：PENDING_CONFIRM → ISSUED。
     */
    @PostMapping("/orders/{orderId}/issue")
    public Result<CheckOrder> issue(@PathVariable Long orderId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            return Result.ok(checkFlowService.issueOrder(orderId, userId));
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    /**
     * 医生驳回 AI 建议的申请单（仅 PENDING_CONFIRM 可驳回）。
     */
    @PostMapping("/orders/{orderId}/cancel")
    public Result<Void> cancel(@PathVariable Long orderId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            checkFlowService.cancelOrder(orderId, userId);
            return Result.ok(null);
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    /**
     * 查询问诊下的检查申请单列表（患者/医生本人可见）。
     */
    @GetMapping("/orders")
    public Result<List<CheckOrder>> list(@RequestParam Long consultId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.PATIENT && role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkFlowService.listOrders(consultId));
    }

    // ===================== 报告上传 + 多模态解读 =====================

    /**
     * 患者上传检查报告图片（关联申请单），自动触发 AI 多模态解读。
     */
    @PostMapping("/reports/upload")
    public Result<Map<String, Object>> uploadReport(@RequestParam("file") MultipartFile file,
                                                    @RequestParam Long consultId,
                                                    @RequestParam Long checkOrderId,
                                                    @RequestParam(required = false) Long orderItemId,
                                                    HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.PATIENT) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            return Result.ok(checkFlowService.uploadAndAnalyzeReport(file, consultId, checkOrderId, userId, orderItemId));
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    /**
     * 医生确认解读报告（ANALYZED → SIGNED，签名后作为诊断/处方依据）。
     */
    @PostMapping("/reports/{reportId}/sign")
    public Result<Report> signReport(@PathVariable Long reportId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            return Result.ok(checkFlowService.signReport(reportId, userId));
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    /**
     * 查询问诊下的报告列表（含解读状态与解读文本）。
     */
    @GetMapping("/reports")
    public Result<List<Report>> listReports(@RequestParam Long consultId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.PATIENT && role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkFlowService.listReports(consultId));
    }

    // ===================== 检查需求评估（assess） =====================

    /**
     * 检查需求评估：基于病历 + 临床指南 RAG 输出结构化判断。
     *
     * <p>仅接诊医生本人可调用；只返回判断结果，不自动开单、不发送患者消息。
     * 医生审核后由后续流程决定是否发消息或签申请单。</p>
     */
    @PostMapping("/consult/{consultId}/assess")
    public Result<CheckAssessmentResult> assess(@PathVariable Long consultId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkAssessmentService.assess(userId, consultId));
    }

    /**
     * 获取最近一次检查评估的完整状态（刷新恢复用）。
     *
     * <p>返回最近评估快照、是否过期、该评估签发的申请单、该评估的医生确认诊断、
     * 问诊下已开具的在线处方。前端据此恢复“已确认/已签发/已有处方”状态，
     * 只有评估过期或不存在时才重新调用模型。</p>
     */
    @GetMapping("/consult/{consultId}/assessment/latest")
    public Result<CheckAssessmentState> latestAssessment(@PathVariable Long consultId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return Result.ok(checkAssessmentStateService.getLatestState(userId, consultId));
    }

    /**
     * 保存医生编辑中的患者回复草稿（自动保存/失焦保存调用）。
     *
     * <p>同一评估引用一份草稿；评估换新后自动使用新评估的模型草稿。刷新页面后由
     * “最新评估状态”接口返回该草稿，从而恢复医生尚未发送的修改。</p>
     */
    @PatchMapping("/assessments/{assessmentId}/reply-draft")
    public Result<Void> saveReplyDraft(@PathVariable Long assessmentId,
                                      @RequestBody ReplyDraftSaveRequest body,
                                      HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            checkAssessmentService.saveReplyDraft(userId, assessmentId, body == null ? null : body.getDraft());
            return Result.ok(null);
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    /**
     * 医生确认检查评估建议并直接签发申请单。
     *
     * <p>医生选择本次评估推荐检查项目的子集后一次确认即生成 ISSUED 申请单，
     * 不再经过 PENDING_CONFIRM；同一评估不可重复签发，同一问诊存在在途申请单时不可再签发。</p>
     */
    @PostMapping("/assessments/{assessmentId}/issue")
    public Result<CheckOrder> issueAssessment(@PathVariable Long assessmentId,
                                             @RequestBody CheckAssessmentIssueRequest body,
                                             HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            List<Long> itemIds = body == null ? null : body.getItemIds();
            return Result.ok(checkAssessmentOrderService.issueOrderFromAssessment(assessmentId, userId, itemIds));
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    /**
     * 医生确认诊断：在评估达到 READY_DIAGNOSIS 后，审核/修改诊断与处置建议并确认。
     *
     * <p>确认记录保存到 sm_diagnosis_confirmation，作为后续处方门禁的依据；
     * 同一评估只允许确认一次。</p>
     */
    @PostMapping("/assessments/{assessmentId}/confirm-diagnosis")
    public Result<DiagnosisConfirmation> confirmDiagnosis(@PathVariable Long assessmentId,
                                                         @RequestBody DiagnosisConfirmRequest body,
                                                         HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            String diagnosis = body == null ? null : body.getDiagnosis();
            String advice = body == null ? null : body.getAdvice();
            return Result.ok(diagnosisConfirmationService.confirmDiagnosis(userId, assessmentId, diagnosis, advice));
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }

    // ===================== 诊断完备性判断 =====================

    /**
     * 触发诊断完备性判断：信息不足 → 返回缺失检查；信息充分 → 输出诊断与处方建议。
     */
    @PostMapping("/consult/{consultId}/readiness")
    public Result<Map<String, Object>> readiness(@PathVariable Long consultId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("currentUserId");
        Role role = (Role) request.getAttribute("currentUserRole");
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        try {
            return Result.ok(checkFlowService.judgeReadiness(consultId));
        } catch (IllegalStateException e) {
            throw new BizException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
    }
}
