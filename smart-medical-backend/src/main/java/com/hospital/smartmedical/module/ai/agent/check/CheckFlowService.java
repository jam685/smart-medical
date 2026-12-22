package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.common.storage.FileStorageService;
import com.hospital.smartmedical.module.ai.agent.llm.LlmClientService;
import com.hospital.smartmedical.module.onlineconsult.entity.ConsultMessage;
import com.hospital.smartmedical.module.onlineconsult.entity.OnlineConsultRecord;
import com.hospital.smartmedical.module.onlineconsult.mapper.ConsultMessageMapper;
import com.hospital.smartmedical.module.onlineconsult.mapper.OnlineConsultRecordMapper;
import com.hospital.smartmedical.module.preconsult.entity.PreConsult;
import com.hospital.smartmedical.module.preconsult.mapper.PreConsultMapper;
import com.hospital.smartmedical.module.report.entity.Report;
import com.hospital.smartmedical.module.report.mapper.ReportMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 检查闭环服务（方案C：不新增图节点，独立 Service 承载检查流程）。
 *
 * <p>职责：AI 检查需求判断（患者消息触发，自动）→ 生成待签发申请单（PENDING_CONFIRM）
 * → 医生签发/驳回 → 申请单查询。报告解读与诊断完备性判断在步骤5接入。</p>
 *
 * <p>防幻觉约束：AI 只能从 sm_check_item 字典中选择检查项目（itemName 精确匹配），
 * 选不中的项目直接丢弃；全部无效视为无需检查。AI 仅建议，医生签发后才生效。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckFlowService {

    /** 申请单状态：AI 建议待医生签发 */
    public static final String STATUS_PENDING = "PENDING_CONFIRM";
    /** 申请单状态：已签发 */
    public static final String STATUS_ISSUED = "ISSUED";
    /** 申请单状态：报告已上传 */
    public static final String STATUS_DONE = "DONE";

    /** 问诊阶段：面诊中 */
    public static final String STAGE_CONSULTING = "CONSULTING";
    /** 问诊阶段：已开检查 */
    public static final String STAGE_CHECK_REQUESTED = "CHECK_REQUESTED";
    /** 问诊阶段：报告已上传 */
    public static final String STAGE_CHECK_DONE = "CHECK_DONE";
    /** 问诊阶段：报告已解读（可出诊断与处方建议） */
    public static final String STAGE_REPORT_ANALYZED = "REPORT_ANALYZED";

    /** 报告解读状态 */
    public static final String ANALYZE_UPLOADED = "UPLOADED";
    public static final String ANALYZE_ANALYZED = "ANALYZED";
    public static final String ANALYZE_SIGNED = "SIGNED";

    /** 注入判断的患者最近消息条数 */
    private static final int RECENT_MSG_COUNT = 6;

    /** 注入判断的预问诊摘要最大条数 */
    private static final int PRE_CONSULT_MAX = 10;

    private final CheckItemMapper checkItemMapper;
    private final CheckOrderMapper checkOrderMapper;
    private final CheckOrderItemMapper checkOrderItemMapper;
    private final OnlineConsultRecordMapper consultRecordMapper;
    private final ConsultMessageMapper consultMessageMapper;
    private final PreConsultMapper preConsultMapper;
    private final ReportMapper reportMapper;
    private final FileStorageService fileStorageService;
    private final LlmClientService llmClientService;
    private final ObjectMapper objectMapper;

    /** 本地上传目录（从 imageUrl 反推本地文件路径供 base64 解读） */
    @Value("${app.upload-dir:./uploads}")
    private String uploadDir;

    // ===================== 1. AI 检查需求判断（已停用自动触发） =====================

    /**
     * AI 检查需求判断：读问诊最近消息 + 预问诊摘要，从字典中选检查项目。
     * 判断需要检查时生成 PENDING_CONFIRM 申请单并推进问诊阶段到 CHECK_REQUESTED。
     *
     * <p>已停用：旧的“患者发消息自动触发”已移除，新的判断入口是
     * {@link CheckAssessmentService#assess(Long, Long)}，结果由医生审核后再决定是否发消息/开单。
     * 本方法仅保留供历史流程参考，不再被任何线上流程调用。</p>
     *
     * @param consultId 在线问诊记录 ID
     * @return 判断结果 Map（needCheck/items/reason/furtherQuestions）；失败返回空 Map
     * @deprecated 请使用 {@link CheckAssessmentService#assess(Long, Long)}
     */
    @Deprecated
    public Map<String, Object> judgeCheckNeeds(Long consultId) {
        OnlineConsultRecord record = consultRecordMapper.selectById(consultId);
        if (record == null) {
            log.warn("[检查判断] 问诊记录不存在：consultId={}", consultId);
            return Map.of();
        }
        // 在途申请单存在时不重复判断（一张单未闭环前不叠加开单）
        Long inflight = checkOrderMapper.selectCount(new LambdaQueryWrapper<CheckOrder>()
                .eq(CheckOrder::getConsultId, consultId)
                .in(CheckOrder::getStatus, STATUS_PENDING, STATUS_ISSUED));
        if (inflight != null && inflight > 0) {
            log.info("[检查判断] 存在在途申请单，跳过：consultId={}", consultId);
            return Map.of();
        }
        try {
            String history = buildRecentMessages(consultId);
            String preSummary = buildPreConsultSummary(record);
            String dictionary = buildCheckDictionary();
            if (history == null || history.isBlank()) {
                return Map.of();
            }
            String system = buildJudgePrompt(dictionary);
            String user = "问诊对话（最近）：\n" + history
                    + (preSummary.isBlank() ? "" : "\n\n预问诊摘要：\n" + preSummary)
                    + "\n\n请判断：该患者目前是否需要开具检查申请单？";
            String llmOut = llmClientService.chat(system, user);
            JsonNode node = parseJson(llmOut);
            if (node == null || !node.path("needCheck").asBoolean(false)) {
                log.info("[检查判断] 无需检查：consultId={}", consultId);
                return Map.of();
            }
            List<CheckItem> picked = matchItems(node);
            if (picked.isEmpty()) {
                log.info("[检查判断] AI 建议的项目均不在字典中，视为无需检查：consultId={}", consultId);
                return Map.of();
            }
            CheckOrder order = buildPendingOrder(record, picked, node.path("reason").asText(""));
            checkOrderMapper.insert(order);
            // 推进问诊阶段
            if (record.getCheckStage() == null || STAGE_CONSULTING.equals(record.getCheckStage())) {
                OnlineConsultRecord update = new OnlineConsultRecord();
                update.setId(record.getId());
                update.setCheckStage(STAGE_CHECK_REQUESTED);
                update.setUpdatedAt(LocalDateTime.now());
                consultRecordMapper.updateById(update);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("needCheck", true);
            result.put("orderId", order.getId());
            result.put("items", picked.stream().map(i -> i.getItemName() + "（" + i.getExecRoom() + "，¥" + i.getReferencePrice() + "）")
                    .collect(Collectors.toList()));
            result.put("reason", order.getAiReason());
            log.info("[检查判断] 已生成待签发申请单：consultId={} orderId={} items={}", consultId, order.getId(), picked.size());
            return result;
        } catch (Exception e) {
            log.warn("[检查判断] 判断失败（不阻断问诊）：consultId={} msg={}", consultId, e.getMessage());
            return Map.of();
        }
    }

    // ===================== 2. 医生签发 / 驳回 =====================

    /**
     * 医生签发申请单：PENDING_CONFIRM → ISSUED。
     *
     * @param orderId  申请单 ID
     * @param doctorId 签发医生 ID
     * @return 更新后的申请单
     */
    public CheckOrder issueOrder(Long orderId, Long doctorId) {
        CheckOrder order = requireOrder(orderId);
        if (!order.getDoctorId().equals(doctorId)) {
            throw new IllegalStateException("仅接诊医生本人可签发检查申请单");
        }
        if (!STATUS_PENDING.equals(order.getStatus())) {
            throw new IllegalStateException("当前状态不可签发：" + order.getStatus());
        }
        CheckOrder update = new CheckOrder();
        update.setId(orderId);
        update.setStatus(STATUS_ISSUED);
        update.setIssuedAt(LocalDateTime.now());
        checkOrderMapper.updateById(update);
        order.setStatus(STATUS_ISSUED);
        order.setIssuedAt(update.getIssuedAt());
        log.info("[检查申请单] 医生已签发：orderId={} doctorId={}", orderId, doctorId);
        return order;
    }

    /**
     * 医生驳回 AI 建议的申请单：仅 PENDING_CONFIRM 可驳回（物理删除，不留脏数据）。
     *
     * @param orderId  申请单 ID
     * @param doctorId 医生 ID
     */
    public void cancelOrder(Long orderId, Long doctorId) {
        CheckOrder order = requireOrder(orderId);
        if (!order.getDoctorId().equals(doctorId)) {
            throw new IllegalStateException("仅接诊医生本人可驳回检查申请单");
        }
        if (!STATUS_PENDING.equals(order.getStatus())) {
            throw new IllegalStateException("当前状态不可驳回：" + order.getStatus());
        }
        checkOrderMapper.deleteById(orderId);
        log.info("[检查申请单] 医生已驳回删除：orderId={} doctorId={}", orderId, doctorId);
    }

    /**
     * 查询问诊下的申请单列表（患者/医生共用，按创建时间正序）。
     *
     * @param consultId 问诊记录 ID
     * @return 申请单列表
     */
    public List<CheckOrder> listOrders(Long consultId) {
        List<CheckOrder> orders = checkOrderMapper.selectList(new LambdaQueryWrapper<CheckOrder>()
                .eq(CheckOrder::getConsultId, consultId)
                .orderByAsc(CheckOrder::getCreatedAt));
        if (orders.isEmpty()) {
            return orders;
        }
        List<Long> orderIds = orders.stream().map(CheckOrder::getId).collect(Collectors.toList());
        List<CheckOrderItem> items = checkOrderItemMapper.selectList(new LambdaQueryWrapper<CheckOrderItem>()
                .in(CheckOrderItem::getOrderId, orderIds)
                .orderByAsc(CheckOrderItem::getId));
        Map<Long, List<CheckOrderItem>> byOrder = items.stream().collect(Collectors.groupingBy(
                CheckOrderItem::getOrderId, LinkedHashMap::new, Collectors.toList()));
        for (CheckOrder order : orders) {
            order.setItems(byOrder.getOrDefault(order.getId(), new ArrayList<>()));
        }
        return orders;
    }

    // ===================== 3. 报告上传 + 多模态解读 =====================

    /**
     * 兼容旧调用：不指定申请单项目时，由服务端推断唯一待上传项目。
     */
    public Map<String, Object> uploadAndAnalyzeReport(MultipartFile file, Long consultId, Long checkOrderId, Long patientId) {
        return uploadAndAnalyzeReport(file, consultId, checkOrderId, patientId, null);
    }

    /**
     * 上传检查报告图片：落 sm_report（关联问诊/申请单/具体检查项目）→ 更新项目状态 → 自动多模态解读。
     *
     * <p>申请单按项目跟踪：每个项目单独记录是否已有报告。项目在申请单未完成前可多次上传/补传；
     * 所有项目都至少有一份报告后，申请单才置为 DONE、问诊阶段进入 CHECK_DONE。</p>
     *
     * <p>解读由 qwen4-max（视觉模型）完成，图片转 base64 内联发送（DashScope 无法访问本机地址）。
     * 解读失败时报告仍保留 UPLOADED 状态，不阻断上传（医生可人工看图）。</p>
     *
     * @param file         报告图片
     * @param consultId    问诊记录 ID
     * @param checkOrderId 检查申请单 ID
     * @param patientId    上传患者 ID
     * @param orderItemId  申请单项目明细 ID（为空时仅在唯一可推断项目时自动选择）
     * @return {reportId, imageUrl, analyzeText, analyzeStatus, orderItemId, itemName, orderStatus, pendingItemCount}
     */
    public Map<String, Object> uploadAndAnalyzeReport(MultipartFile file, Long consultId, Long checkOrderId,
                                                      Long patientId, Long orderItemId) {
        OnlineConsultRecord record = consultRecordMapper.selectById(consultId);
        if (record == null || !record.getPatientId().equals(patientId)) {
            throw new IllegalStateException("问诊记录不存在或不属于当前患者");
        }
        CheckOrder order = checkOrderMapper.selectById(checkOrderId);
        if (order == null || !order.getConsultId().equals(consultId)) {
            throw new IllegalStateException("检查申请单不存在或与问诊不匹配");
        }
        if (!STATUS_ISSUED.equals(order.getStatus())) {
            throw new IllegalStateException("仅已签发的申请单可上传报告");
        }

        // 1) 定位本次报告对应的检查项目
        List<CheckOrderItem> items = checkOrderItemMapper.selectList(new LambdaQueryWrapper<CheckOrderItem>()
                .eq(CheckOrderItem::getOrderId, checkOrderId)
                .orderByAsc(CheckOrderItem::getId));
        if (items.isEmpty()) {
            // 兼容历史申请单未回填项目明细的情况：按 item_ids JSON 即时生成项目行
            items = materializeOrderItems(order);
        }
        if (items.isEmpty()) {
            throw new IllegalStateException("检查申请单缺少项目明细，请重新签发检查申请单");
        }
        CheckOrderItem target = resolveUploadItem(items, orderItemId);

        // 2) 保存图片并落报告（UPLOADED），同一次报告关联到具体检查项目
        String imageUrl = fileStorageService.saveImage(file, "reports");
        Report report = new Report();
        report.setPatientId(patientId);
        report.setConsultId(consultId);
        report.setCheckOrderId(checkOrderId);
        report.setCheckOrderItemId(target.getId());
        report.setReportType("CHECK_REPORT");
        report.setImageUrl(imageUrl);
        report.setUploadedBy(patientId);
        report.setStatus(ANALYZE_UPLOADED);
        report.setAnalyzeStatus(ANALYZE_UPLOADED);
        report.setCreatedAt(LocalDateTime.now());
        reportMapper.insert(report);

        // 3) 推进项目状态；仅当全部项目都有报告后，申请单才 DONE
        if (!CheckOrderItem.STATUS_REPORTED.equals(target.getStatus())) {
            CheckOrderItem itemUpdate = new CheckOrderItem();
            itemUpdate.setId(target.getId());
            itemUpdate.setStatus(CheckOrderItem.STATUS_REPORTED);
            itemUpdate.setUpdatedAt(LocalDateTime.now());
            checkOrderItemMapper.updateById(itemUpdate);
            target.setStatus(CheckOrderItem.STATUS_REPORTED);
        }
        long pendingCount = items.stream()
                .filter(i -> !CheckOrderItem.STATUS_REPORTED.equals(i.getStatus()))
                .count();
        boolean allReported = pendingCount == 0;
        if (allReported) {
            LocalDateTime now = LocalDateTime.now();
            CheckOrder orderUpdate = new CheckOrder();
            orderUpdate.setId(checkOrderId);
            orderUpdate.setStatus(STATUS_DONE);
            orderUpdate.setDoneAt(now);
            checkOrderMapper.updateById(orderUpdate);

            OnlineConsultRecord consultUpdate = new OnlineConsultRecord();
            consultUpdate.setId(consultId);
            consultUpdate.setCheckStage(STAGE_CHECK_DONE);
            consultUpdate.setUpdatedAt(now);
            consultRecordMapper.updateById(consultUpdate);
        }

        // 4) 自动多模态解读（失败降级：报告保留，医生人工看图）
        String analyzeText = null;
        String analyzeStatus = ANALYZE_UPLOADED;
        try {
            analyzeText = analyzeReportImage(imageUrl);
            analyzeStatus = ANALYZE_ANALYZED;
        } catch (Exception e) {
            log.warn("[检查报告] 多模态解读失败（保留上传，医生可人工看图）：reportId={} msg={}", report.getId(), e.getMessage());
        }
        if (analyzeText != null) {
            Report analyzeUpdate = new Report();
            analyzeUpdate.setId(report.getId());
            analyzeUpdate.setAnalyzeText(analyzeText);
            analyzeUpdate.setAnalyzeStatus(analyzeStatus);
            reportMapper.updateById(analyzeUpdate);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reportId", report.getId());
        result.put("imageUrl", imageUrl);
        result.put("analyzeText", analyzeText);
        result.put("analyzeStatus", analyzeStatus);
        result.put("orderItemId", target.getId());
        result.put("itemId", target.getItemId());
        result.put("itemName", target.getItemName());
        result.put("orderStatus", allReported ? STATUS_DONE : STATUS_ISSUED);
        result.put("pendingItemCount", pendingCount);
        result.put("allItemsReported", allReported);
        log.info("[检查报告] 上传并解读完成：reportId={} consultId={} orderId={} orderItemId={} analyzeStatus={} orderStatus={} pendingItems={}",
                report.getId(), consultId, checkOrderId, target.getId(), analyzeStatus,
                allReported ? STATUS_DONE : STATUS_ISSUED, pendingCount);
        return result;
    }

    /**
     * 确认本次上传对应哪个检查项目。
     * 未传 orderItemId 时：只有一个项目，或只有一个待上传项目时自动推断；多项目多待上传时要求调用方明确选择。
     */
    private CheckOrderItem resolveUploadItem(List<CheckOrderItem> items, Long orderItemId) {
        if (orderItemId != null) {
            for (CheckOrderItem item : items) {
                if (orderItemId.equals(item.getId())) {
                    return item;
                }
            }
            throw new IllegalStateException("检查项目不属于该申请单");
        }
        List<CheckOrderItem> pending = items.stream()
                .filter(i -> !CheckOrderItem.STATUS_REPORTED.equals(i.getStatus()))
                .collect(Collectors.toList());
        if (pending.size() == 1) {
            return pending.get(0);
        }
        if (pending.isEmpty()) {
            throw new IllegalStateException("该申请单所有检查项目均已有报告，不能继续上传");
        }
        if (items.size() == 1) {
            return items.get(0);
        }
        throw new IllegalStateException("该申请单包含多个待上传的检查项目，请指定要上传报告的项目");
    }

    /**
     * 历史申请单未回填项目明细时，按 item_ids JSON 即时生成项目行（兼容旧数据）。
     */
    private List<CheckOrderItem> materializeOrderItems(CheckOrder order) {
        List<CheckOrderItem> result = new ArrayList<>();
        if (order.getItemIds() == null || order.getItemIds().isBlank()) {
            return result;
        }
        try {
            JsonNode arr = objectMapper.readTree(order.getItemIds());
            if (!arr.isArray()) {
                return result;
            }
            LocalDateTime now = LocalDateTime.now();
            String itemStatus = STATUS_DONE.equals(order.getStatus())
                    ? CheckOrderItem.STATUS_REPORTED : CheckOrderItem.STATUS_PENDING;
            for (JsonNode n : arr) {
                if (!n.hasNonNull("itemId")) {
                    continue;
                }
                String itemName = n.path("itemName").asText("");
                if (itemName.isBlank()) {
                    continue;
                }
                CheckOrderItem item = new CheckOrderItem();
                item.setOrderId(order.getId());
                item.setItemId(n.get("itemId").asLong());
                item.setItemName(itemName);
                item.setCategory(n.hasNonNull("category") ? n.get("category").asText() : null);
                item.setExecRoom(n.hasNonNull("execRoom") ? n.get("execRoom").asText() : null);
                item.setPrice(n.hasNonNull("price") ? n.get("price").decimalValue() : null);
                item.setStatus(itemStatus);
                item.setCreatedAt(now);
                item.setUpdatedAt(now);
                checkOrderItemMapper.insert(item);
                result.add(item);
            }
        } catch (Exception e) {
            log.warn("[检查报告] 申请单项目明细即时生成失败：orderId={} msg={}", order.getId(), e.getMessage());
        }
        return result;
    }

    /**
     * 医生确认解读：ANALYZED → SIGNED（签名后报告作为诊断/处方依据）。
     *
     * @param reportId 报告 ID
     * @param doctorId 确认医生 ID
     * @return 更新后的报告
     */
    public Report signReport(Long reportId, Long doctorId) {
        Report report = reportMapper.selectById(reportId);
        if (report == null) {
            throw new IllegalStateException("报告不存在：" + reportId);
        }
        if (report.getConsultId() == null) {
            throw new IllegalStateException("该报告未关联问诊，不可确认解读");
        }
        OnlineConsultRecord record = consultRecordMapper.selectById(report.getConsultId());
        if (record == null || !record.getDoctorId().equals(doctorId)) {
            throw new IllegalStateException("仅接诊医生本人可确认解读");
        }
        if (!ANALYZE_ANALYZED.equals(report.getAnalyzeStatus())) {
            throw new IllegalStateException("当前状态不可确认解读：" + report.getAnalyzeStatus());
        }
        Report update = new Report();
        update.setId(reportId);
        update.setAnalyzeStatus(ANALYZE_SIGNED);
        reportMapper.updateById(update);
        report.setAnalyzeStatus(ANALYZE_SIGNED);
        log.info("[检查报告] 医生确认解读：reportId={} doctorId={}", reportId, doctorId);
        return report;
    }

    /**
     * 查询问诊下的报告列表（含解读状态与文本）。
     *
     * @param consultId 问诊记录 ID
     * @return 报告列表
     */
    public List<Report> listReports(Long consultId) {
        return reportMapper.selectList(new LambdaQueryWrapper<Report>()
                .eq(Report::getConsultId, consultId)
                .orderByAsc(Report::getCreatedAt));
    }

    // ===================== 4. 诊断完备性判断 + 处方门禁 =====================

    /**
     * 诊断完备性判断：综合预问诊摘要、问诊消息、已解读报告与申请单状态，
     * 由 AI 判断信息是否足以给出初步诊断与处方建议。
     *
     * <p>canDiagnose=true 时输出 diagnosisDraft/prescriptionAdvice 并推进问诊阶段到
     * REPORT_ANALYZED；canDiagnose=false 时输出还缺哪些检查（nextItems 供继续开单），
     * 且不输出任何诊断/处方内容（合规门禁）。</p>
     *
     * @param consultId 问诊记录 ID
     * @return 判断结果 Map
     */
    public Map<String, Object> judgeReadiness(Long consultId) {
        OnlineConsultRecord record = consultRecordMapper.selectById(consultId);
        if (record == null) {
            throw new IllegalStateException("问诊记录不存在：" + consultId);
        }
        // 无任何已解读报告：直接返回信息不足（不调用模型，成本与幻觉双保险）
        List<Report> reports = listReports(consultId);
        long signedCount = reports.stream().filter(r -> ANALYZE_SIGNED.equals(r.getAnalyzeStatus())).count();
        if (signedCount == 0) {
            Map<String, Object> insufficient = new LinkedHashMap<>();
            insufficient.put("canDiagnose", false);
            insufficient.put("missing", "尚未有任何经医生确认解读的检查报告，不能给出初步诊断。");
            insufficient.put("nextItems", List.of());
            insufficient.put("diagnosisDraft", "");
            insufficient.put("prescriptionAdvice", "");
            insufficient.put("notes", "请先完成检查并上传报告，医生确认解读后再进行诊断。");
            return insufficient;
        }
        String system = "你是医院诊断完备性判断助手。基于患者信息与已解读报告，判断信息是否足以给出初步诊断与处方建议。\n"
                + "严格规则：1.未见到检查报告或信息不足时，canDiagnose=false，且 diagnosisDraft 与 prescriptionAdvice 必须为空；"
                + "2.诊断与处方建议仅供医生参考，需医生最终确认；3.只输出 JSON，不要解释、不要 Markdown。\n"
                + "输出格式：{\"canDiagnose\":true/false,\"missing\":\"还缺什么信息/检查及原因\","
                + "\"nextItems\":[\"还需要的检查项目名\"],\"diagnosisDraft\":\"初步诊断建议\","
                + "\"prescriptionAdvice\":\"处方建议\",\"notes\":\"注意事项\"}";
        String user = "预问诊摘要：\n" + buildPreConsultSummary(record)
                + "\n\n问诊对话（最近）：\n" + buildRecentMessages(consultId)
                + "\n\n已解读检查报告：\n" + buildReportTexts(reports)
                + "\n\n请判断诊断完备性。";
        String llmOut = llmClientService.chat(system, user);
        JsonNode node = parseJson(llmOut);
        Map<String, Object> result = new LinkedHashMap<>();
        boolean canDiagnose = node != null && node.path("canDiagnose").asBoolean(false);
        result.put("canDiagnose", canDiagnose);
        result.put("missing", node == null ? "AI 判断失败，请重试" : node.path("missing").asText(""));
        result.put("nextItems", node == null ? List.of() : toList(node.path("nextItems")));
        if (canDiagnose) {
            result.put("diagnosisDraft", node.path("diagnosisDraft").asText(""));
            result.put("prescriptionAdvice", node.path("prescriptionAdvice").asText(""));
            result.put("notes", node.path("notes").asText(""));
            // 推进问诊阶段：可出诊断与处方建议
            OnlineConsultRecord update = new OnlineConsultRecord();
            update.setId(consultId);
            update.setCheckStage(STAGE_REPORT_ANALYZED);
            update.setUpdatedAt(LocalDateTime.now());
            consultRecordMapper.updateById(update);
        } else {
            // 信息不足：不输出任何诊断/处方内容（合规硬约束）
            result.put("diagnosisDraft", "");
            result.put("prescriptionAdvice", "");
            result.put("notes", "信息尚不足以诊断，请按缺失项继续完善检查。");
        }
        log.info("[诊断完备性] consultId={} canDiagnose={}", consultId, canDiagnose);
        return result;
    }

    /**
     * 旧版处方门禁：校验该问诊是否存在医生确认解读的报告。
     *
     * <p>已停用：正式处方门禁已切换到
     * {@link DiagnosisConfirmationService#assertPrescriptionAllowed(Long, Long)}
     * （基于医生确认诊断，并接入 PrescriptionServiceImpl）；本方法仅保留作历史参考。</p>
     *
     * @param consultId 问诊记录 ID
     * @deprecated 请使用 {@link DiagnosisConfirmationService#assertPrescriptionAllowed(Long, Long)}
     */
    @Deprecated
    public void assertDiagnosable(Long consultId) {
        if (consultId == null) {
            throw new IllegalStateException("缺少问诊记录，无法校验检查闭环状态");
        }
        List<Report> reports = listReports(consultId);
        boolean signed = reports.stream().anyMatch(r -> ANALYZE_SIGNED.equals(r.getAnalyzeStatus()));
        if (!signed) {
            throw new IllegalStateException("尚未有经医生确认解读的检查报告，不能生成处方建议（请先完成检查闭环）");
        }
    }

    // ===================== 内部工具（报告解读/完备性） =====================

    /**
     * 多模态解读报告图片：imageUrl 反推本地文件 → base64 → qwen4-max。
     *
     * @param imageUrl 报告图片可访问地址（含 context-path）
     * @return 解读文本
     */
    private String analyzeReportImage(String imageUrl) {
        String localPath = resolveLocalImagePath(imageUrl);
        return llmClientService.analyzeImages(
                "你是医院检查报告解读助手。请客观解读报告图片："
                        + "1.报告类型与主要检查项目；2.异常指标及其偏离参考范围的情况；"
                        + "3.需要结合临床进一步确认的信息。"
                        + "严格客观，不下诊断结论，不编造图片中不存在的内容，输出直接解读文本。",
                "患者上传的检查报告", List.of(localPath));
    }

    /**
     * 把报告图片 URL（/api/smart-medical/v1/uploads/reports/xxx.jpg）反推为本地文件绝对路径。
     */
    private String resolveLocalImagePath(String imageUrl) {
        String marker = "/uploads/";
        int idx = imageUrl.indexOf(marker);
        if (idx < 0) {
            throw new IllegalStateException("报告图片地址格式不支持本地解读：" + imageUrl);
        }
        String sub = imageUrl.substring(idx + marker.length());
        return Paths.get(uploadDir, sub).toAbsolutePath().normalize().toString();
    }

    /**
     * 拼装已解读报告文本（供完备性判断输入）。
     */
    private String buildReportTexts(List<Report> reports) {
        StringBuilder sb = new StringBuilder();
        for (Report r : reports) {
            String text = r.getAnalyzeText();
            if (text != null && !text.isBlank()) {
                sb.append("【报告#").append(r.getId())
                        .append(" 解读状态=").append(r.getAnalyzeStatus()).append("】\n")
                        .append(text).append("\n\n");
            }
        }
        return sb.length() == 0 ? "（暂无解读文本）" : sb.toString();
    }

    /**
     * JsonNode 数组转字符串列表。
     */
    private List<String> toList(JsonNode array) {
        List<String> list = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode n : array) {
                String s = n.asText("");
                if (!s.isBlank()) {
                    list.add(s);
                }
            }
        }
        return list;
    }

    // ===================== 内部工具 =====================

    /**
     * 组装 AI 判断的系统提示词（含检查字典与输出格式约束）。
     */
    private String buildJudgePrompt(String dictionary) {
        return "你是医院检查需求判断助手。根据患者对话与预问诊摘要，判断是否需要开具检查申请单。\n"
                + "可用检查项目字典（只能从其中选择，禁止编造）：\n" + dictionary + "\n"
                + "规则：1.患者信息不足以给出初步诊疗方向时，才需要检查；2.项目必须从字典中精确选择；"
                + "3.未见到任何检查报告前，不得下诊断结论；4.只需输出 JSON，不要解释、不要 Markdown。\n"
                + "输出格式：{\"needCheck\":true/false,\"items\":[\"血常规\",\"胸片\"],\"reason\":\"为什么需要检查\",\"furtherQuestions\":[\"还缺什么信息\"]}\n"
                + "不需要检查时：{\"needCheck\":false,\"items\":[],\"reason\":\"\",\"furtherQuestions\":[]}";
    }

    /**
     * 组装检查字典文本（AI 候选集）。
     */
    private String buildCheckDictionary() {
        List<CheckItem> items = checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getStatus, "ACTIVE"));
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (CheckItem item : items) {
            sb.append(idx++).append(". ").append(item.getItemName())
                    .append("（").append(item.getExecRoom()).append("，¥").append(item.getReferencePrice())
                    .append("）：").append(item.getScene()).append("\n");
        }
        return sb.toString();
    }

    /**
     * 读问诊最近消息（患者/医生交替文本，图片消息标注 [图片]）。
     */
    private String buildRecentMessages(Long consultId) {
        List<ConsultMessage> messages = consultMessageMapper.selectList(
                new LambdaQueryWrapper<ConsultMessage>()
                        .eq(ConsultMessage::getConsultId, consultId)
                        .orderByDesc(ConsultMessage::getCreatedAt)
                        .last("LIMIT " + RECENT_MSG_COUNT));
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ConsultMessage m = messages.get(i);
            String who = "PATIENT".equals(m.getSender()) ? "患者" : "医生";
            String text = m.getContent() == null || m.getContent().isBlank() ? "[图片]" : m.getContent();
            sb.append(who).append("：").append(text).append("\n");
        }
        return sb.toString();
    }

    /**
     * 组装预问诊摘要（患者发言拼接，最多 10 条）。
     */
    private String buildPreConsultSummary(OnlineConsultRecord record) {
        if (record.getPreConsultSessionId() == null || record.getPreConsultSessionId().isBlank()) {
            return "";
        }
        List<PreConsult> list = preConsultMapper.selectList(new LambdaQueryWrapper<PreConsult>()
                .eq(PreConsult::getSessionId, record.getPreConsultSessionId())
                .eq(PreConsult::getSender, "PATIENT")
                .orderByAsc(PreConsult::getId));
        if (list == null || list.isEmpty()) {
            return "";
        }
        List<String> texts = list.stream()
                .map(PreConsult::getContent)
                .filter(c -> c != null && !c.isBlank())
                .collect(Collectors.toList());
        if (texts.isEmpty()) {
            return "";
        }
        return String.join("；", texts.subList(0, Math.min(PRE_CONSULT_MAX, texts.size())));
    }

    /**
     * AI 输出的检查项目名精确匹配字典（防幻觉：不存在的项目丢弃）。
     */
    private List<CheckItem> matchItems(JsonNode node) {
        List<CheckItem> all = checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getStatus, "ACTIVE"));
        Map<String, CheckItem> byName = all.stream()
                .collect(Collectors.toMap(CheckItem::getItemName, i -> i, (a, b) -> a));
        List<CheckItem> picked = new ArrayList<>();
        JsonNode items = node.path("items");
        if (items.isArray()) {
            for (JsonNode nameNode : items) {
                CheckItem item = byName.get(nameNode.asText("").trim());
                if (item != null && !picked.contains(item)) {
                    picked.add(item);
                }
            }
        }
        return picked;
    }

    /**
     * 组装待签发申请单（itemIds 为 JSON 明细）。
     */
    private CheckOrder buildPendingOrder(OnlineConsultRecord record, List<CheckItem> picked, String reason) {
        CheckOrder order = new CheckOrder();
        order.setConsultId(record.getId());
        order.setPatientId(record.getPatientId());
        order.setDoctorId(record.getDoctorId());
        order.setAiReason(reason == null || reason.isBlank() ? "AI 建议进一步检查" : reason);
        order.setStatus(STATUS_PENDING);
        order.setCreatedAt(LocalDateTime.now());
        try {
            List<Map<String, Object>> items = new ArrayList<>();
            for (CheckItem item : picked) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("itemId", item.getId());
                m.put("itemName", item.getItemName());
                m.put("price", item.getReferencePrice() == null ? BigDecimal.ZERO : item.getReferencePrice());
                items.add(m);
            }
            order.setItemIds(objectMapper.writeValueAsString(items));
        } catch (Exception e) {
            order.setItemIds("[]");
        }
        return order;
    }

    /**
     * 解析 AI 输出的 JSON（允许模型输出带代码块围栏，做宽松提取）。
     */
    private JsonNode parseJson(String llmOut) {
        if (llmOut == null || llmOut.isBlank()) {
            return null;
        }
        try {
            String text = llmOut.trim();
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return null;
            }
            return objectMapper.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            log.warn("[检查判断] AI 输出 JSON 解析失败：{}", llmOut.length() > 100 ? llmOut.substring(0, 100) : llmOut);
            return null;
        }
    }

    /**
     * 读取申请单（不存在抛异常）。
     */
    private CheckOrder requireOrder(Long orderId) {
        CheckOrder order = checkOrderMapper.selectById(orderId);
        if (order == null) {
            throw new IllegalStateException("检查申请单不存在：" + orderId);
        }
        return order;
    }
}
