package com.hospital.smartmedical.module.ai.agent.check;

import com.hospital.smartmedical.module.prescription.vo.PrescriptionVO;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 医生端检查评估“最新状态”载荷。
 *
 * <p>用于页面刷新后恢复：最近一次评估快照、它是否已过期、由它签发的申请单、
 * 该评估是否已经医生确认诊断、以及问诊下已开具的在线处方。</p>
 */
@Data
public class CheckAssessmentState {

    /** 最近一次评估结果（未评估过为 null） */
    private CheckAssessmentResult assessment;

    /** 该评估已直接签发的申请单 ID（未签发为 null） */
    private Long issuedOrderId;

    /** 该评估对应的医生确认诊断（仅当确认诊断正是基于这份评估时为非空） */
    private DiagnosisConfirmation confirmedDiagnosis;

    /** 问诊下已开具的在线处方列表 */
    private List<PrescriptionVO> prescriptions = new ArrayList<>();

    /** 最近评估是否已过期：患者有新消息，或医生新确认了报告解读 */
    private boolean stale;

    /** 当前最后一条患者消息 ID（未评估过时前端用于判断是否需要发起评估） */
    private Long currentLastPatientMessageId;
}
