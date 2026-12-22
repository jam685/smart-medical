package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.common.enums.Role;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.module.onlineconsult.entity.ConsultMessage;
import com.hospital.smartmedical.module.onlineconsult.entity.OnlineConsultRecord;
import com.hospital.smartmedical.module.onlineconsult.mapper.ConsultMessageMapper;
import com.hospital.smartmedical.module.onlineconsult.mapper.OnlineConsultRecordMapper;
import com.hospital.smartmedical.module.prescription.service.PrescriptionService;
import com.hospital.smartmedical.module.report.entity.Report;
import com.hospital.smartmedical.module.report.mapper.ReportMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 医生端检查评估状态恢复服务。
 *
 * <p>读取最近一次评估快照，并判断它是否仍然覆盖当前患者消息与已确认解读报告；
 * 同时带出该评估的签发申请单、确认诊断与问诊下已开具的在线处方，供页面刷新后恢复状态，
 * 避免每次刷新都重新调用大模型。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckAssessmentStateService {

    private final CheckAssessmentMapper checkAssessmentMapper;
    private final OnlineConsultRecordMapper consultRecordMapper;
    private final ConsultMessageMapper consultMessageMapper;
    private final ReportMapper reportMapper;
    private final DiagnosisConfirmationService diagnosisConfirmationService;
    private final PrescriptionService prescriptionService;
    private final ObjectMapper objectMapper;

    /**
     * 获取问诊最近一次检查评估的完整状态。
     *
     * @param doctorId  当前医生 ID（必须是该问诊的接诊医生）
     * @param consultId 问诊记录 ID
     * @return 最新状态（没有评估时 assessment 为 null，stale=true）
     */
    public CheckAssessmentState getLatestState(Long doctorId, Long consultId) {
        OnlineConsultRecord consult = consultRecordMapper.selectById(consultId);
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (doctorId == null || !doctorId.equals(consult.getDoctorId())) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }

        List<ConsultMessage> messages = consultMessageMapper.selectList(new LambdaQueryWrapper<ConsultMessage>()
                .eq(ConsultMessage::getConsultId, consultId)
                .orderByAsc(ConsultMessage::getId));
        List<Report> reports = reportMapper.selectList(new LambdaQueryWrapper<Report>()
                .eq(Report::getConsultId, consultId)
                .orderByAsc(Report::getCreatedAt));
        Long currentLastPatientMessageId = lastPatientMessageId(messages);
        String currentSignature = CheckAssessmentSignature.build(currentLastPatientMessageId, reports);

        CheckAssessmentState state = new CheckAssessmentState();
        state.setCurrentLastPatientMessageId(currentLastPatientMessageId);
        // 包含当前就诊的处方：接诊管理已开方时，检查评估面板也能看到并阻止重复开方
        state.setPrescriptions(prescriptionService.listEncounterPrescriptions(consultId, doctorId, Role.DOCTOR));

        CheckAssessmentRecord latest = checkAssessmentMapper.selectOne(new LambdaQueryWrapper<CheckAssessmentRecord>()
                .eq(CheckAssessmentRecord::getConsultId, consultId)
                .orderByDesc(CheckAssessmentRecord::getId)
                .last("LIMIT 1"));
        if (latest == null) {
            state.setAssessment(null);
            state.setStale(true);
            return state;
        }

        CheckAssessmentResult result;
        try {
            result = objectMapper.readValue(latest.getResultJson(), CheckAssessmentResult.class);
        } catch (Exception e) {
            log.warn("[检查评估状态] 最新评估快照解析失败：assessmentId={} msg={}", latest.getId(), e.getMessage());
            result = null;
        }
        if (result == null) {
            // 快照损坏：视为过期，让医生端重新评估
            state.setAssessment(null);
            state.setIssuedOrderId(latest.getIssuedOrderId());
            state.setStale(true);
            return state;
        }
        result.setAssessmentId(latest.getId());
        // 医生编辑中的回复草稿优先于模型草稿；null 表示未编辑，回退 resultJson 里的模型草稿
        if (latest.getReplyDraftText() != null) {
            result.setPatientReplyDraft(latest.getReplyDraftText());
        }
        state.setAssessment(result);
        state.setIssuedOrderId(latest.getIssuedOrderId());
        boolean stale = latest.getContextSignature() == null
                || !latest.getContextSignature().equals(currentSignature);
        state.setStale(stale);

        // 只有确认诊断正是基于这份最新评估时才返回，避免旧诊断掩盖新评估的待确认状态
        DiagnosisConfirmation confirmation = diagnosisConfirmationService.getLatestConfirmedForConsult(consultId);
        if (confirmation != null && latest.getId().equals(confirmation.getAssessmentId())) {
            state.setConfirmedDiagnosis(confirmation);
        }
        return state;
    }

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
}
