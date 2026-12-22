package com.hospital.smartmedical.module.ai.agent.check;

import com.hospital.smartmedical.module.report.entity.Report;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

/**
 * 检查评估输入上下文签名。
 *
 * <p>用于回答“最近一次评估是否还覆盖当前信息”。只有会要求重新评估的事件才进入签名：
 * 1) 最后一条患者消息 ID 变化（患者有新陈述）；
 * 2) 医生 SIGNED 的报告集合变化（新报告被确认解读）。
 * 签发申请单、确认诊断、开具处方、上传但未确认的报告不改变签名。</p>
 */
final class CheckAssessmentSignature {

    private CheckAssessmentSignature() {
    }

    /**
     * 计算上下文签名（SHA-256）。
     *
     * @param lastPatientMessageId 最后一条患者消息 ID（无则 null）
     * @param reports              当前问诊下的全部报告
     * @return 64 位十六进制签名
     */
    static String build(Long lastPatientMessageId, List<Report> reports) {
        List<Long> signedIds = new ArrayList<>();
        if (reports != null) {
            for (Report r : reports) {
                if (r != null && r.getId() != null
                        && CheckFlowService.ANALYZE_SIGNED.equalsIgnoreCase(r.getAnalyzeStatus())) {
                    signedIds.add(r.getId());
                }
            }
        }
        Collections.sort(signedIds);
        String raw = "v1|msg=" + (lastPatientMessageId == null ? "" : lastPatientMessageId)
                + "|signed=" + signedIds;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("检查评估上下文签名计算失败", e);
        }
    }
}
