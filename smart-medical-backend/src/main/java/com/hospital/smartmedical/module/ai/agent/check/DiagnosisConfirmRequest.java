package com.hospital.smartmedical.module.ai.agent.check;

import lombok.Data;

/**
 * 医生确认诊断请求（未填写时回退到评估结果中的诊断/建议草稿）。
 */
@Data
public class DiagnosisConfirmRequest {

    /** 医生确认/修改后的诊断（最长 500 字） */
    private String diagnosis;

    /** 医生确认/修改后的处置建议（最长 1000 字） */
    private String advice;
}
