package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 医生确认诊断记录（sm_diagnosis_confirmation）。
 *
 * <p>由医生基于 READY_DIAGNOSIS 阶段的检查评估确认，作为后续处方门禁的依据。
 * 同一评估只允许确认一次；诊断与建议内容需医生审核/修改后保存。</p>
 */
@Data
@TableName("sm_diagnosis_confirmation")
public class DiagnosisConfirmation implements Serializable {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属在线问诊记录 */
    private Long consultId;

    /** 来源检查需求评估记录 */
    private Long assessmentId;

    private Long patientId;

    private Long doctorId;

    /** 医生确认的诊断 */
    private String diagnosis;

    /** 医生确认的处置建议 */
    private String advice;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
