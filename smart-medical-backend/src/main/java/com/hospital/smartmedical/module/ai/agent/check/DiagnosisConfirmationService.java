package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.module.onlineconsult.entity.OnlineConsultRecord;
import com.hospital.smartmedical.module.onlineconsult.mapper.OnlineConsultRecordMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 医生确认诊断与处方门禁。
 *
 * <p>流程：检查评估到了 READY_DIAGNOSIS（可初步诊断）后，医生审核/修改诊断与处置建议并确认，
 * 记录保存到 sm_diagnosis_confirmation。处方门禁只对“已进入新检查评估流程的患者-医生”生效：
 * 有评估但还没有医生确认诊断时，不允许开处方；未进入该流程的旧线下患者保持原有开方行为。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DiagnosisConfirmationService {

    private static final int MAX_DIAGNOSIS_LEN = 500;
    private static final int MAX_ADVICE_LEN = 1000;

    private final DiagnosisConfirmationMapper diagnosisConfirmationMapper;
    private final CheckAssessmentMapper checkAssessmentMapper;
    private final OnlineConsultRecordMapper consultRecordMapper;
    private final ObjectMapper objectMapper;

    /**
     * 医生确认某项评估的诊断与处置建议。
     *
     * @param doctorId     当前医生 ID（必须是评估所属问诊的接诊医生）
     * @param assessmentId 检查需求评估记录 ID
     * @param diagnosis    医生确认/修改后的诊断；传 null 时回退到评估草稿
     * @param advice       医生确认/修改后的处置建议；传 null 时回退到评估草稿
     * @return 已保存的确认记录
     */
    @Transactional
    public DiagnosisConfirmation confirmDiagnosis(Long doctorId, Long assessmentId,
                                                  String diagnosis, String advice) {
        CheckAssessmentRecord assessment = checkAssessmentMapper.selectById(assessmentId);
        if (assessment == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "检查需求评估记录不存在");
        }
        if (doctorId == null || !doctorId.equals(assessment.getDoctorId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅接诊医生本人可确认诊断");
        }
        OnlineConsultRecord consult = consultRecordMapper.selectById(assessment.getConsultId());
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "问诊记录不存在");
        }
        if (consult.getDoctorId() == null || !consult.getDoctorId().equals(doctorId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅接诊医生本人可确认诊断");
        }
        if ("CLOSED".equalsIgnoreCase(consult.getStatus())) {
            throw new IllegalStateException("问诊已关闭，不能确认诊断");
        }
        if (!CheckAssessmentService.STAGE_READY_DIAGNOSIS.equals(assessment.getStage())) {
            throw new IllegalStateException("当前评估阶段不可确认诊断：" + assessment.getStage());
        }
        Long confirmed = diagnosisConfirmationMapper.selectCount(new LambdaQueryWrapper<DiagnosisConfirmation>()
                .eq(DiagnosisConfirmation::getAssessmentId, assessmentId));
        if (confirmed != null && confirmed > 0) {
            throw new IllegalStateException("该评估已确认诊断，请勿重复提交");
        }

        CheckAssessmentResult result;
        try {
            result = objectMapper.readValue(assessment.getResultJson(), CheckAssessmentResult.class);
        } catch (Exception e) {
            throw new IllegalStateException("评估结果无法读取，请重新评估");
        }
        // 仅当请求字段为 null（未提供）时才回退草稿；显式传空字符串表示医生清空
        // 同时清理“最终诊断需医生确认/建议医生结合…确认诊断”等草稿元提示，避免进入正式诊断与处方
        String finalDiagnosis = DiagnosisTextSanitizer.cleanDiagnosis(
                diagnosis == null ? result.getDiagnosisDraft() : diagnosis.trim());
        String finalAdvice = DiagnosisTextSanitizer.cleanAdvice(
                advice == null ? result.getAdviceDraft() : advice.trim());
        if (finalDiagnosis == null || finalDiagnosis.isBlank()) {
            throw new IllegalStateException("请填写确认的诊断");
        }
        if (finalDiagnosis.length() > MAX_DIAGNOSIS_LEN) {
            throw new IllegalStateException("诊断内容不能超过 " + MAX_DIAGNOSIS_LEN + " 字");
        }
        finalAdvice = finalAdvice == null ? "" : finalAdvice;
        if (finalAdvice.length() > MAX_ADVICE_LEN) {
            throw new IllegalStateException("处置建议不能超过 " + MAX_ADVICE_LEN + " 字");
        }

        LocalDateTime now = LocalDateTime.now();
        DiagnosisConfirmation confirmation = new DiagnosisConfirmation();
        confirmation.setConsultId(consult.getId());
        confirmation.setAssessmentId(assessmentId);
        confirmation.setPatientId(consult.getPatientId());
        confirmation.setDoctorId(doctorId);
        confirmation.setDiagnosis(finalDiagnosis);
        confirmation.setAdvice(finalAdvice);
        confirmation.setCreatedAt(now);
        confirmation.setUpdatedAt(now);
        try {
            diagnosisConfirmationMapper.insert(confirmation);
        } catch (DuplicateKeyException e) {
            throw new IllegalStateException("该评估已确认诊断，请勿重复提交");
        }
        log.info("[诊断确认] 医生已确认诊断：assessmentId={} consultId={} doctorId={} diagnosisLength={}",
                assessmentId, consult.getId(), doctorId, finalDiagnosis.length());
        return confirmation;
    }

    /**
     * 取某次问诊最近一条医生确认诊断（在线问诊开处方时使用）。
     *
     * @param consultId 问诊记录 ID
     * @return 最新确认诊断；未确认时返回 null
     */
    public DiagnosisConfirmation getLatestConfirmedForConsult(Long consultId) {
        if (consultId == null) {
            return null;
        }
        return diagnosisConfirmationMapper.selectOne(new LambdaQueryWrapper<DiagnosisConfirmation>()
                .eq(DiagnosisConfirmation::getConsultId, consultId)
                .orderByDesc(DiagnosisConfirmation::getId)
                .last("LIMIT 1"));
    }

    /**
     * 处方门禁：医生开具处方前调用。
     *
     * <p>规则：若该患者-医生存在检查评估记录，则必须至少有一条医生确认诊断记录；
     * 若不存在任何检查评估记录（旧线下就诊流程），保持原有行为不拦截。</p>
     *
     * @param patientId 患者 ID
     * @param doctorId  医生 ID
     * @return 最近一条医生确认诊断记录；旧线下流程无需确认时返回 null
     */
    public DiagnosisConfirmation assertPrescriptionAllowed(Long patientId, Long doctorId) {
        if (patientId == null || doctorId == null) {
            return null;
        }
        // 取最近一条确认诊断，处方将关联该记录
        DiagnosisConfirmation confirmed = diagnosisConfirmationMapper.selectOne(
                new LambdaQueryWrapper<DiagnosisConfirmation>()
                        .eq(DiagnosisConfirmation::getPatientId, patientId)
                        .eq(DiagnosisConfirmation::getDoctorId, doctorId)
                        .orderByDesc(DiagnosisConfirmation::getId)
                        .last("LIMIT 1"));
        if (confirmed != null) {
            return confirmed;
        }
        // 没有确认诊断时，判断该患者-医生是否进入过新检查评估流程
        List<OnlineConsultRecord> consults = consultRecordMapper.selectList(new LambdaQueryWrapper<OnlineConsultRecord>()
                .eq(OnlineConsultRecord::getPatientId, patientId)
                .eq(OnlineConsultRecord::getDoctorId, doctorId));
        if (consults.isEmpty()) {
            return null;
        }
        List<Long> consultIds = consults.stream().map(OnlineConsultRecord::getId).toList();
        Long assessmentCount = checkAssessmentMapper.selectCount(new LambdaQueryWrapper<CheckAssessmentRecord>()
                .in(CheckAssessmentRecord::getConsultId, consultIds));
        if (assessmentCount == null || assessmentCount == 0) {
            return null;
        }
        throw new BizException(ErrorCode.PARAM_ERROR,
                "该患者已进入检查评估流程，请先在检查评估面板确认诊断，再开具处方");
    }
}
