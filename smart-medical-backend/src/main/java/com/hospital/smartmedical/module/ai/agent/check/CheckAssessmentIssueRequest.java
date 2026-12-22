package com.hospital.smartmedical.module.ai.agent.check;

import lombok.Data;

import java.util.List;

/**
 * 医生确认检查评估建议并直接签发申请单的请求。
 */
@Data
public class CheckAssessmentIssueRequest {

    /**
     * 医生最终确认的检查项目 ID。
     *
     * <p>推荐项必须来自本次评估；RECOMMEND_TESTS 阶段可额外补选 ACTIVE 目录内、
     * 候选外的项目（由 CheckAssessmentOrderService 校验并回表取权威数据）。</p>
     */
    private List<Long> itemIds;
}
