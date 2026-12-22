/**
 * 检查闭环接口模块（对应后端 CheckFlowController，前缀 /ai/check-flow）
 *   GET    /ai/check-flow/orders?consultId=          申请单列表
 *   POST   /ai/check-flow/orders/{orderId}/issue    医生签发申请单
 *   POST   /ai/check-flow/orders/{orderId}/cancel   医生驳回申请单
 *   GET    /ai/check-flow/reports?consultId=        报告列表（含 AI 解读）
 *   POST   /ai/check-flow/reports/upload            患者上传报告图片（自动 AI 解读）
 *   POST   /ai/check-flow/reports/{reportId}/sign   医生确认解读
 *   POST   /ai/check-flow/consult/{consultId}/readiness  诊断完备性判断
 */
import request from './request'

/**
 * 查询问诊下的检查申请单列表
 * @param {number|string} consultId 问诊记录 ID
 * @returns {Promise<Array>} 申请单列表（含 itemIds JSON 明细与状态）
 */
export function listCheckOrders(consultId) {
  return request.get('/ai/check-flow/orders', { params: { consultId } })
}

/**
 * 医生签发检查申请单
 * @param {number} orderId 申请单 ID
 */
export function issueCheckOrder(orderId) {
  return request.post(`/ai/check-flow/orders/${orderId}/issue`)
}

/**
 * 医生驳回 AI 建议的申请单（仅待签发状态可驳回）
 * @param {number} orderId 申请单 ID
 */
export function cancelCheckOrder(orderId) {
  return request.post(`/ai/check-flow/orders/${orderId}/cancel`)
}

/**
 * 查询问诊下的检查报告列表（含 AI 解读文本与解读状态）
 * @param {number|string} consultId 问诊记录 ID
 * @returns {Promise<Array>} 报告列表
 */
export function listCheckReports(consultId) {
  return request.get('/ai/check-flow/reports', { params: { consultId } })
}

/**
 * 患者上传检查报告图片（自动触发 AI 多模态解读）
 * 申请单按项目跟踪：orderItemId 指定本次报告对应的检查项目；同一申请单未完成前可多次上传。
 * @param {number|string} consultId    问诊记录 ID
 * @param {number} checkOrderId        检查申请单 ID
 * @param {File} file                  报告图片
 * @param {number} [orderItemId]       申请单项目明细 ID（不传时仅在唯一项目场景由后端推断）
 * @returns {Promise<{reportId, imageUrl, analyzeText, analyzeStatus, orderItemId, itemName, orderStatus, pendingItemCount}>}
 */
export function uploadCheckReport(consultId, checkOrderId, file, orderItemId) {
  const form = new FormData()
  form.append('file', file)
  const params = { consultId, checkOrderId }
  if (orderItemId != null) params.orderItemId = orderItemId
  // 上传后需等待多模态解读，放宽超时
  return request.post('/ai/check-flow/reports/upload', form, {
    params,
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 120000,
  })
}

/**
 * 医生确认解读报告（ANALYZED → SIGNED，签名后作为诊断/处方依据）
 * @param {number} reportId 报告 ID
 */
export function signCheckReport(reportId) {
  return request.post(`/ai/check-flow/reports/${reportId}/sign`)
}

/**
 * 触发诊断完备性判断（医生端）
 * @param {number|string} consultId 问诊记录 ID
 * @returns {Promise<{canDiagnose, missing, nextItems, diagnosisDraft, prescriptionAdvice, notes}>}
 */
export function judgeCheckReadiness(consultId) {
  return request.post(`/ai/check-flow/consult/${consultId}/readiness`)
}

/**
 * 医生端：检查需求评估（结构化输出 + 临床指南 RAG，不自动开单/发消息）。
 * 模型可能重试多次，耗时可达数十秒，单独放宽超时。
 * @param {number|string} consultId 问诊记录 ID
 * @returns {Promise<object>} {stage, redFlags, hypotheses, missingInfo, recommendedTests,
 *   diagnosisDraft, adviceDraft, patientReplyDraft, doctorSummary, warnings, sources, guidelineAvailable, assessedAt}
 */
export function assessCheckFlow(consultId) {
  return request.post(`/ai/check-flow/consult/${consultId}/assess`, null, { timeout: 240000 })
}

/**
 * 读取问诊最近一次检查评估的完整状态（刷新恢复用，不调用模型）
 * @param {number|string} consultId 问诊记录 ID
 * @returns {Promise<object>} {assessment, issuedOrderId, confirmedDiagnosis, prescriptions[], stale, currentLastPatientMessageId}
 */
export function fetchLatestCheckState(consultId) {
  return request.get(`/ai/check-flow/consult/${consultId}/assessment/latest`)
}

/**
 * 医生确认检查评估建议并直接签发申请单。
 * 推荐项必须来自本次评估；RECOMMEND_TESTS 阶段可额外传 ACTIVE 目录内的医生手动补选项
 * （至少保留一项推荐项）；同一评估不可重复签发。
 * @param {number} assessmentId 评估记录 ID
 * @param {number[]} itemIds 医生勾选的推荐项 + 手动补选项 ID
 * @returns {Promise<object>} 已签发（ISSUED）的检查申请单
 */
export function issueAssessmentOrder(assessmentId, itemIds) {
  return request.post(`/ai/check-flow/assessments/${assessmentId}/issue`, { itemIds }, { timeout: 30000 })
}

/**
 * 供医生手动补选使用的 ACTIVE 检查项目列表/搜索（非候选检索）。
 * 仅建议检查阶段且评估已有推荐项时由界面展示补选入口；最终签发由后端校验阶段与 ACTIVE 状态。
 * @param {string} [q] 项目名/别名/场景/类别/科室关键词
 * @returns {Promise<Array>} ACTIVE 检查项目列表
 */
export function fetchCheckItemOptions(q) {
  return request.get('/ai/check-flow/items/options', { params: { q: q || undefined }, timeout: 15000 })
}

/**
 * 医生确认诊断（评估达到 READY_DIAGNOSIS 后）。
 * 确认记录落库，作为后续处方门禁的依据；同一评估只能确认一次。
 * @param {number} assessmentId 评估记录 ID
 * @param {object} payload { diagnosis, advice }
 * @returns {Promise<object>} 已保存的诊断确认记录
 */
export function confirmAssessmentDiagnosis(assessmentId, payload) {
  return request.post(`/ai/check-flow/assessments/${assessmentId}/confirm-diagnosis`, payload, { timeout: 30000 })
}

/**
 * 保存医生编辑中的患者回复草稿（自动保存/失焦保存用）
 * @param {number} assessmentId 评估记录 ID
 * @param {string} draft 草稿文本（空字符串表示清空）
 */
export function saveAssessmentReplyDraft(assessmentId, draft) {
  return request.patch(`/ai/check-flow/assessments/${assessmentId}/reply-draft`, { draft }, { timeout: 15000 })
}
