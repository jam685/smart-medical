package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.module.onlineconsult.entity.OnlineConsultRecord;
import com.hospital.smartmedical.module.onlineconsult.mapper.OnlineConsultRecordMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 医生确认检查评估建议并直接签发申请单。
 *
 * <p>医生选择本次评估推荐检查项目的子集后，一次确认直接生成 ISSUED 申请单，
 * 不再经过旧的 PENDING_CONFIRM（AI 建议待签发）状态。关键约束：</p>
 * <ul>
 *   <li>只能由评估所属问诊的接诊医生本人操作；</li>
 *   <li>推荐项必须来自本次评估（评估结果中的推荐项目均已通过候选/指南校验）；</li>
 *   <li>医生可以在 RECOMMEND_TESTS 阶段补选 ACTIVE 目录内、候选外的检查项目，作为检索漏召回的补充；
 *       至少保留一项推荐项，且补选不改变 ASK_MORE/NO_TEST/READY_DIAGNOSIS/MANUAL_REVIEW 等阶段的开单边界；</li>
 *   <li>同一评估不可重复签发；同一问诊存在在途申请单时不可再签发新单；</li>
 *   <li>申请单、评估已签发关联、问诊阶段推进在同一事务中完成。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckAssessmentOrderService {

    private final CheckAssessmentMapper checkAssessmentMapper;
    private final CheckOrderMapper checkOrderMapper;
    private final CheckOrderItemMapper checkOrderItemMapper;
    private final CheckItemMapper checkItemMapper;
    private final OnlineConsultRecordMapper consultRecordMapper;
    private final ObjectMapper objectMapper;

    /**
     * 医生确认本次评估的建议检查并直接签发申请单。
     *
     * @param assessmentId 评估记录 ID
     * @param doctorId     当前医生 ID
     * @param itemIds      医生勾选确认的检查项目 ID
     * @return 已签发（ISSUED）的检查申请单
     */
    @Transactional
    public CheckOrder issueOrderFromAssessment(Long assessmentId, Long doctorId, List<Long> itemIds) {
        CheckAssessmentRecord assessment = checkAssessmentMapper.selectById(assessmentId);
        if (assessment == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "检查需求评估记录不存在");
        }
        if (doctorId == null || !doctorId.equals(assessment.getDoctorId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅接诊医生本人可签发检查申请单");
        }
        OnlineConsultRecord consult = consultRecordMapper.selectById(assessment.getConsultId());
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "问诊记录不存在");
        }
        if (consult.getDoctorId() == null || !consult.getDoctorId().equals(doctorId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅接诊医生本人可签发检查申请单");
        }
        if ("CLOSED".equalsIgnoreCase(consult.getStatus())) {
            throw new IllegalStateException("问诊已关闭，不能签发检查申请单");
        }
        if (assessment.getIssuedOrderId() != null) {
            throw new IllegalStateException("该评估已签发申请单 #" + assessment.getIssuedOrderId());
        }
        if (!CheckAssessmentService.STAGE_RECOMMEND_TESTS.equals(assessment.getStage())
                && !CheckAssessmentService.STAGE_URGENT.equals(assessment.getStage())) {
            throw new IllegalStateException("当前评估阶段不可签发检查申请单：" + assessment.getStage());
        }

        CheckAssessmentResult result;
        try {
            result = objectMapper.readValue(assessment.getResultJson(), CheckAssessmentResult.class);
        } catch (Exception e) {
            throw new IllegalStateException("评估结果无法读取，请重新评估");
        }

        // 本次评估推荐项目（以落库快照为准）
        Map<Long, CheckAssessmentResult.RecommendedTest> recommended = new LinkedHashMap<>();
        if (result.getRecommendedTests() != null) {
            for (CheckAssessmentResult.RecommendedTest t : result.getRecommendedTests()) {
                if (t.getItemId() != null) {
                    recommended.putIfAbsent(t.getItemId(), t);
                }
            }
        }
        if (recommended.isEmpty()) {
            throw new IllegalStateException("本次评估没有可签发的建议检查项目");
        }

        Set<Long> selected = new LinkedHashSet<>();
        if (itemIds != null) {
            for (Long id : itemIds) {
                if (id != null) {
                    selected.add(id);
                }
            }
        }
        if (selected.isEmpty()) {
            throw new IllegalStateException("请选择至少一个检查项目");
        }
        if (selected.stream().noneMatch(recommended::containsKey)) {
            throw new IllegalStateException("请至少选择一项本次评估推荐的检查项目；手动补选项目不能替代推荐项");
        }
        List<Long> manualIds = new ArrayList<>();
        for (Long id : selected) {
            if (!recommended.containsKey(id)) {
                if (!CheckAssessmentService.STAGE_RECOMMEND_TESTS.equals(assessment.getStage())) {
                    throw new IllegalStateException("当前阶段不允许补选候选外检查项目（itemId=" + id + "）");
                }
                manualIds.add(id);
            }
        }

        // 项目仍须为 ACTIVE（防止评估后项目被停用）；补选项目也必须回表校验
        List<CheckItem> activeItems = checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getStatus, "ACTIVE"));
        Map<Long, CheckItem> activeById = activeItems.stream()
                .collect(Collectors.toMap(CheckItem::getId, item -> item, (a, b) -> a));
        for (Long id : selected) {
            if (!activeById.containsKey(id)) {
                throw new IllegalStateException("检查项目已停用或不存在（itemId=" + id + "）");
            }
        }

        // 同一问诊一次只允许存在一张在途申请单
        Long inflight = checkOrderMapper.selectCount(new LambdaQueryWrapper<CheckOrder>()
                .eq(CheckOrder::getConsultId, consult.getId())
                .in(CheckOrder::getStatus, CheckFlowService.STATUS_PENDING, CheckFlowService.STATUS_ISSUED));
        if (inflight != null && inflight > 0) {
            throw new IllegalStateException("当前问诊已有在途检查申请单，请等待报告或结束本轮后再签发");
        }

        // 解析最终项目：推荐项用评估快照；医生手动补选项回表取 ACTIVE 权威数据
        List<ResolvedItem> resolved = new ArrayList<>();
        for (Long id : selected) {
            CheckAssessmentResult.RecommendedTest t = recommended.get(id);
            if (t != null) {
                resolved.add(new ResolvedItem(t.getItemId(), t.getItemName(), t.getCategory(), t.getExecRoom(),
                        t.getReferencePrice(), t.getPurpose(), t.getTargetHypotheses(), t.getExpectedImpact(),
                        t.getEvidenceLevel(), t.getSourceIds(), false));
            } else {
                CheckItem item = activeById.get(id);
                resolved.add(new ResolvedItem(item.getId(), item.getItemName(), item.getCategory(), item.getExecRoom(),
                        item.getReferencePrice(), "医生手动补选（候选外，未经模型推荐与指南引用校验）",
                        List.of(), "", "DOCTOR_MANUAL", List.of(), true));
            }
        }

        // 组装申请单项目明细：保留项目快照 + 检查目的/依据，供报告与后续轮次追溯
        List<Map<String, Object>> items = new ArrayList<>();
        for (ResolvedItem r : resolved) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("itemId", r.itemId());
            m.put("itemName", r.itemName());
            m.put("category", r.category());
            m.put("execRoom", r.execRoom());
            m.put("price", r.price());
            m.put("purpose", r.purpose());
            m.put("targetHypotheses", r.targetHypotheses());
            m.put("expectedImpact", r.expectedImpact());
            m.put("evidenceLevel", r.evidenceLevel());
            m.put("sourceIds", r.sourceIds());
            m.put("manual", r.manual());
            items.add(m);
        }
        String itemJson;
        try {
            itemJson = objectMapper.writeValueAsString(items);
        } catch (Exception e) {
            throw new IllegalStateException("检查项目明细生成失败");
        }

        LocalDateTime now = LocalDateTime.now();
        CheckOrder order = new CheckOrder();
        order.setConsultId(consult.getId());
        order.setPatientId(consult.getPatientId());
        order.setDoctorId(doctorId);
        order.setItemIds(itemJson);
        order.setAiReason(buildAiReason(assessmentId, result, manualIds.size()));
        order.setStatus(CheckFlowService.STATUS_ISSUED);
        order.setCreatedAt(now);
        order.setIssuedAt(now);
        checkOrderMapper.insert(order);

        // 按项目生成明细行：后续报告按项目跟踪，所有项目都有报告后申请单才 DONE
        List<CheckOrderItem> orderItems = new ArrayList<>();
        for (ResolvedItem r : resolved) {
            CheckOrderItem oi = new CheckOrderItem();
            oi.setOrderId(order.getId());
            oi.setItemId(r.itemId());
            oi.setItemName(r.itemName());
            oi.setCategory(r.category());
            oi.setExecRoom(r.execRoom());
            oi.setPrice(r.price());
            oi.setStatus(CheckOrderItem.STATUS_PENDING);
            oi.setCreatedAt(now);
            oi.setUpdatedAt(now);
            checkOrderItemMapper.insert(oi);
            orderItems.add(oi);
        }
        order.setItems(orderItems);

        // 原子占用评估记录：并发重复签发只有一个能成功
        int updated = checkAssessmentMapper.update(null, new LambdaUpdateWrapper<CheckAssessmentRecord>()
                .eq(CheckAssessmentRecord::getId, assessmentId)
                .isNull(CheckAssessmentRecord::getIssuedOrderId)
                .set(CheckAssessmentRecord::getIssuedOrderId, order.getId())
                .set(CheckAssessmentRecord::getIssuedAt, now));
        if (updated != 1) {
            throw new IllegalStateException("该评估已被签发，请刷新后查看");
        }

        // 推进问诊阶段为“已开检查”；后续报告上传会继续推进
        OnlineConsultRecord consultUpdate = new OnlineConsultRecord();
        consultUpdate.setId(consult.getId());
        consultUpdate.setCheckStage(CheckFlowService.STAGE_CHECK_REQUESTED);
        consultUpdate.setUpdatedAt(now);
        consultRecordMapper.updateById(consultUpdate);

        log.info("[检查申请单] 医生确认评估建议并直接签发：assessmentId={} orderId={} consultId={} doctorId={} items={} manual={}",
                assessmentId, order.getId(), consult.getId(), doctorId, selected.size(), manualIds.size());
        return order;
    }

    /**
     * 申请单的 AI 建议理由：来源于本次评估说明，并标注评估记录 ID 以便追溯；
     * 如有医生手动补选，追加说明。
     */
    private String buildAiReason(Long assessmentId, CheckAssessmentResult result, int manualCount) {
        String summary = result.getDoctorSummary();
        String reason = (summary == null || summary.isBlank())
                ? "医生确认检查评估建议"
                : "医生确认检查评估建议（评估#" + assessmentId + "）：" + summary;
        if (manualCount > 0) {
            reason = reason + "；另有医生手动补选候选外检查项目 " + manualCount + " 项";
        }
        return reason.length() > 1000 ? reason.substring(0, 1000) : reason;
    }

    /** 医生最终选择的检查项目解析结果（推荐项快照或医生手动补选项目）。 */
    private record ResolvedItem(Long itemId, String itemName, String category, String execRoom,
                                BigDecimal price, String purpose, List<String> targetHypotheses,
                                String expectedImpact, String evidenceLevel, List<String> sourceIds,
                                boolean manual) {
    }
}
