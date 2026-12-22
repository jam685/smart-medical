<script setup>
/**
 * 医生端「检查需求评估」面板：
 * 展示 assess 的结构化结果（阶段/假设/缺失信息/建议检查/指南来源），
 * 并展示经模型生成的患者回复草稿；医生可修改后审核发送。
 *
 * 数据来源：
 *   POST /ai/check-flow/consult/{consultId}/assess （评估结果落库，但不自动开单、不自动发消息）
 *   POST /ai/check-flow/assessments/{assessmentId}/issue （医生勾选确认后直接签发申请单）
 *   POST /online-consults/{consultId}/confirm-reply （医生确认发送，写入患者消息流）
 */
import { ref, computed, watch, onBeforeUnmount } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, MagicStick, Promotion } from '@element-plus/icons-vue'
import {
  assessCheckFlow, issueAssessmentOrder, confirmAssessmentDiagnosis,
  fetchLatestCheckState, saveAssessmentReplyDraft, fetchCheckItemOptions,
} from '@/api/checkflow'
import { confirmConsultReply } from '@/api/onlineconsult'
import OnlinePrescriptionDialog from '@/components/checkflow/OnlinePrescriptionDialog.vue'

const props = defineProps({
  /** 问诊记录 ID */
  consultId: { type: [Number, String], required: true },
  /** 当前是否允许回复患者/签发检查（未关闭且已接诊） */
  canReply: { type: Boolean, default: true },
  /** 触发自动评估的标识：最后一条患者消息 ID；变化时自动重新评估 */
  autoKey: { type: Number, default: 0 },
  /** 外部刷新令牌：医生确认报告解读后递增，自动重新评估 */
  refreshKey: { type: Number, default: 0 },
})
const emit = defineEmits(['replied', 'issued'])

/** 评估结果 */
const assessment = ref(null)
/** 评估中 */
const loading = ref(false)
/** 评估失败信息 */
const error = ref('')
/** 医生正在审核的患者回复草稿（可编辑） */
const draft = ref('')
/** 发送中 */
const sending = ref(false)
/** 医生勾选确认的推荐检查项目 ID（默认全选本次推荐项目） */
const selectedIds = ref([])
/** 医生在 RECOMMEND_TESTS 阶段手动补选的候选外 ACTIVE 项目 */
const manualExtras = ref([])
/** 手动补选弹窗及选项 */
const manualDialogVisible = ref(false)
const manualOptions = ref([])
const manualOptionsLoading = ref(false)
const manualKeyword = ref('')
const manualSelectedIds = ref([])
/** 签发申请单中 */
const issuing = ref(false)
/** 已签发的申请单（用于按钮禁用与结果提示） */
const issuedOrder = ref(null)
/** 医生可编辑的诊断草稿（READY_DIAGNOSIS 阶段） */
const diagnosisInput = ref('')
/** 医生可编辑的处置建议草稿 */
const adviceInput = ref('')
/** 确认诊断中 */
const confirmingDiagnosis = ref(false)
/** 已确认诊断记录（null=未确认） */
const confirmedDiagnosis = ref(null)
/** 在线问诊开处方弹窗可见性 */
const prescriptionDialogVisible = ref(false)
/** 本问诊已开具的在线处方列表 */
const existingPrescriptions = ref([])
/** 回复草稿自动保存状态：'' / saving / saved / error */
const draftSaveStatus = ref('')
/** 回复草稿防抖定时器 */
let draftSaveTimer = null
/** 待保存的草稿（{ assessmentId, draft }） */
let pendingDraftSave = null
/** 草稿保存串行队列，保证旧请求不会覆盖新内容 */
let draftSaveChain = Promise.resolve()
/** 已自动评估过的 autoKey，避免重复触发 */
let lastAutoKey = 0
/** 评估进行中又有新的刷新请求时，等当前评估结束后补跑一次 */
let pendingRefresh = false

/** 阶段展示文案与样式 */
const STAGE_META = {
  URGENT: { text: '紧急 · 立即线下评估', cls: 'st-urgent' },
  RECOMMEND_TESTS: { text: '建议线下检查', cls: 'st-tests' },
  ASK_MORE: { text: '需补充信息', cls: 'st-ask' },
  NO_TEST: { text: '暂不需检查', cls: 'st-no' },
  AWAIT_REPORT: { text: '等待报告', cls: 'st-wait' },
  READY_DIAGNOSIS: { text: '可初步诊断', cls: 'st-ready' },
  MANUAL_REVIEW: { text: '需医生人工判断', cls: 'st-manual' },
}
const stageMeta = computed(() => {
  const stage = assessment.value?.stage
  return STAGE_META[stage] || { text: stage || '未评估', cls: 'st-manual' }
})
/** 当前是否允许签发申请单：必须已有落库评估、已勾选项目、未签发且当前可操作 */
const canIssue = computed(() => {
  const a = assessment.value
  return !!props.canReply && !!a && a.assessmentId != null && !issuedOrder.value && !issuing.value
    && (a.stage === 'RECOMMEND_TESTS' || a.stage === 'URGENT')
    && selectedIds.value.length > 0
})
/** 是否允许打开手动补选：仅建议检查阶段、已有推荐项、已勾选至少一项推荐、未签发 */
const canAddManual = computed(() => {
  const a = assessment.value
  return !!props.canReply && !!a && a.assessmentId != null && !issuedOrder.value && !issuing.value
    && a.stage === 'RECOMMEND_TESTS'
    && (a.recommendedTests?.length || 0) > 0
    && selectedIds.value.length > 0
})
/** 手动补选弹窗中可选的候选外项目：排除推荐项与已补选项，按关键词本地过滤 */
const filteredManualOptions = computed(() => {
  const a = assessment.value
  const recommendedIds = new Set((a?.recommendedTests || []).map(t => t.itemId))
  const extraIds = new Set(manualExtras.value.map(x => x.itemId))
  const k = (manualKeyword.value || '').trim().toLowerCase()
  return (manualOptions.value || []).filter(opt => {
    if (recommendedIds.has(opt.id) || extraIds.has(opt.id)) return false
    if (!k) return true
    const text = [opt.itemName, opt.aliases, opt.scene, opt.category, opt.execRoom]
      .filter(Boolean).join(' ').toLowerCase()
    return text.includes(k)
  })
})
/** 最终参与签发的项目 ID：推荐勾选项 + 医生手动补选项 */
const allIssueIds = computed(() => {
  const ids = [...selectedIds.value]
  for (const m of manualExtras.value) {
    if (m?.itemId != null && !ids.includes(m.itemId)) ids.push(m.itemId)
  }
  return ids
})

function likelihoodLabel(v) {
  if (v === 'HIGH') return '可能性高'
  if (v === 'LOW') return '可能性低'
  return '可能性中'
}
function priorityLabel(v) {
  if (v === 'URGENT') return '紧急'
  if (v === 'OPTIONAL') return '可选'
  return '常规'
}
function evidenceLabel(v) {
  if (v === 'GUIDELINE_DIRECT') return '指南直接支持'
  return '依据指南推断'
}
/** 根据来源编号找指南名称 */
function sourceLabel(sourceId) {
  const s = assessment.value?.sources?.find(x => x.sourceId === sourceId)
  if (!s) return sourceId
  return s.chunkTitle ? `${s.documentName} · ${s.chunkTitle}` : s.documentName
}
/** 根据来源编号取原文摘要（悬浮提示用） */
function sourceText(sourceId) {
  return assessment.value?.sources?.find(x => x.sourceId === sourceId)?.text || ''
}
function scoreText(score) {
  return score == null ? '' : Math.round(Number(score) * 100) + '%'
}
/** 诊断确认时间展示 */
function formatConfirmTime(t) {
  if (!t) return ''
  return String(t).replace('T', ' ').slice(0, 19)
}

/** 取消尚未触发的草稿保存定时器 */
function cancelDraftSaveTimer() {
  if (draftSaveTimer) {
    clearTimeout(draftSaveTimer)
    draftSaveTimer = null
  }
}

/** 丢弃尚未发送的草稿保存任务（切换评估/应用新状态时使用） */
function clearPendingDraftSave() {
  cancelDraftSaveTimer()
  pendingDraftSave = null
}

/** 按顺序保存草稿，避免旧请求后返回覆盖新内容 */
function enqueueDraftSave(assessmentId, text) {
  draftSaveStatus.value = 'saving'
  draftSaveChain = draftSaveChain
    .catch(() => {})
    .then(() => saveAssessmentReplyDraft(assessmentId, text))
    .then(() => {
      draftSaveStatus.value = 'saved'
    })
    .catch(() => {
      draftSaveStatus.value = 'error'
    })
  return draftSaveChain
}

/** 输入时防抖保存（600ms） */
function scheduleDraftSave() {
  if (loading.value) return
  const assessmentId = assessment.value?.assessmentId
  if (assessmentId == null) return
  pendingDraftSave = { assessmentId, draft: draft.value }
  cancelDraftSaveTimer()
  draftSaveTimer = setTimeout(() => {
    draftSaveTimer = null
    const pending = pendingDraftSave
    pendingDraftSave = null
    if (pending) enqueueDraftSave(pending.assessmentId, pending.draft)
  }, 600)
}

/** 立即保存待保存草稿（失焦、刷新恢复前、组件卸载时调用） */
function flushDraftSaveNow() {
  cancelDraftSaveTimer()
  const pending = pendingDraftSave
  pendingDraftSave = null
  if (pending) return enqueueDraftSave(pending.assessmentId, pending.draft)
  return draftSaveChain
}

/** 草稿保存状态文案 */
function draftSaveText(s) {
  if (s === 'saving') return '保存中…'
  if (s === 'saved') return '草稿已保存'
  if (s === 'error') return '保存失败'
  return ''
}

/** 清空手动补选状态（切换评估/刷新/签发后使用） */
function resetManualSelection() {
  manualExtras.value = []
  manualDialogVisible.value = false
  manualSelectedIds.value = []
  manualKeyword.value = ''
}

/** 打开手动补选弹窗并加载 ACTIVE 目录 */
async function openManualDialog() {
  if (!canAddManual.value) {
    ElMessage.warning('仅在建议检查阶段、已有推荐项且至少勾选一项推荐时，才可补选候选外项目')
    return
  }
  manualKeyword.value = ''
  manualSelectedIds.value = []
  manualDialogVisible.value = true
  manualOptionsLoading.value = true
  try {
    manualOptions.value = await fetchCheckItemOptions()
  } catch (e) {
    manualOptions.value = []
  } finally {
    manualOptionsLoading.value = false
  }
}

/** 把手动补选的候选外项目加入已选列表 */
function addManualExtras() {
  if (!manualSelectedIds.value.length) return
  const picked = manualOptions.value.filter(o => manualSelectedIds.value.includes(o.id))
  for (const opt of picked) {
    if (!manualExtras.value.some(x => x.itemId === opt.id)) {
      manualExtras.value.push({
        itemId: opt.id,
        itemName: opt.itemName,
        category: opt.category,
        execRoom: opt.execRoom,
        referencePrice: opt.referencePrice,
      })
    }
  }
  manualSelectedIds.value = []
  manualKeyword.value = ''
  manualDialogVisible.value = false
  ElMessage.success(`已加入 ${picked.length} 项补选检查项目`)
}

/** 移除手动补选项 */
function removeManualExtra(itemId) {
  manualExtras.value = manualExtras.value.filter(x => x.itemId !== itemId)
}

/** 将后端“最新状态”应用到界面（刷新恢复、评估后同步共用） */
function applyState(state) {
  resetManualSelection()
  clearPendingDraftSave()
  draftSaveStatus.value = ''
  const res = state?.assessment || null
  assessment.value = res
  draft.value = res?.patientReplyDraft || ''
  issuedOrder.value = state?.issuedOrderId ? { id: state.issuedOrderId } : null
  confirmedDiagnosis.value = state?.confirmedDiagnosis || null
  existingPrescriptions.value = state?.prescriptions || []
  diagnosisInput.value = res?.diagnosisDraft || ''
  adviceInput.value = res?.adviceDraft || ''
  // 默认全选推荐项目，由医生取消不需要的项目后再确认签发
  selectedIds.value = (res?.recommendedTests || [])
    .map(t => t.itemId)
    .filter(id => id != null)
  error.value = ''
  if (!confirmedDiagnosis.value) prescriptionDialogVisible.value = false
}

/** 仅应用评估 POST 的返回结果（读取完整状态失败时的兜底） */
function applyAssessmentResult(res) {
  resetManualSelection()
  clearPendingDraftSave()
  draftSaveStatus.value = ''
  assessment.value = res || null
  draft.value = res?.patientReplyDraft || ''
  issuedOrder.value = null
  confirmedDiagnosis.value = null
  diagnosisInput.value = res?.diagnosisDraft || ''
  adviceInput.value = res?.adviceDraft || ''
  selectedIds.value = (res?.recommendedTests || [])
    .map(t => t.itemId)
    .filter(id => id != null)
  error.value = ''
  prescriptionDialogVisible.value = false
}

/** 调用模型重新评估，并随后读取完整状态（申请单/确认诊断/处方/过期标记） */
async function performAssess() {
  try {
    const res = await assessCheckFlow(props.consultId)
    let state = null
    try {
      state = await fetchLatestCheckState(props.consultId)
    } catch (_) {
      state = null
    }
    if (state && state.assessment) applyState(state)
    else applyAssessmentResult(res)
  } catch (e) {
    error.value = e?.message || '检查需求评估失败'
  }
}

/**
 * 读取最新状态；只有评估已过期、尚无评估但有患者消息时，才重新调用模型。
 * 刷新页面如果评估仍然有效，直接恢复，不重新调模型。
 */
async function syncLatestState() {
  if (loading.value) {
    pendingRefresh = true
    return
  }
  loading.value = true
  error.value = ''
  try {
    await flushDraftSaveNow()
    const state = await fetchLatestCheckState(props.consultId)
    if (state && state.assessment && state.stale === false) {
      applyState(state)
    } else if (state && (state.assessment || state.currentLastPatientMessageId != null)) {
      await performAssess()
    } else {
      applyState(state || { assessment: null })
    }
  } catch (e) {
    error.value = e?.message || '读取检查评估状态失败'
  } finally {
    loading.value = false
    if (pendingRefresh) {
      pendingRefresh = false
      syncLatestState()
    }
  }
}

/** 手动“重新评估”：强制重新调用模型 */
async function runAssess() {
  if (loading.value) {
    pendingRefresh = true
    return
  }
  loading.value = true
  error.value = ''
  try {
    await flushDraftSaveNow()
    await performAssess()
  } finally {
    loading.value = false
    if (pendingRefresh) {
      pendingRefresh = false
      syncLatestState()
    }
  }
}

/** 自动/事件触发的状态同步（不强制调用模型） */
function requestStateSync() {
  if (loading.value) {
    pendingRefresh = true
    return
  }
  syncLatestState()
}

/** 审核发送：调用现有 confirm-reply 写入医生消息，患者端可见 */
async function sendDraft() {
  const a = assessment.value
  if (!props.canReply) {
    ElMessage.warning('当前问诊状态不可回复患者')
    return
  }
  const text = (draft.value || '').trim()
  if (!text) {
    ElMessage.warning('回复草稿为空，请先填写或重新评估')
    return
  }
  try {
    await ElMessageBox.confirm(
      '请确认已将 AI 草稿核对为可靠内容；发送后该回复会出现在患者端对话中。',
      '发送回复确认',
      { confirmButtonText: '确认发送', cancelButtonText: '再检查一下', type: 'warning' },
    )
  } catch {
    return
  }
  sending.value = true
  try {
    await confirmConsultReply(props.consultId, { finalReply: text })
    ElMessage.success('回复已发送给患者')
    // 已发送的草稿清空并持久化，避免刷新后重新出现
    clearPendingDraftSave()
    draft.value = ''
    if (a?.assessmentId != null) enqueueDraftSave(a.assessmentId, '')
    emit('replied')
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    sending.value = false
  }
}

/**
 * 医生确认勾选的建议检查并直接签发申请单。
 * 申请单直接为 ISSUED；同一评估/同一问诊存在在途申请单时后端会拒绝。
 */
async function issueSelected() {
  const a = assessment.value
  if (!a || a.assessmentId == null) {
    ElMessage.warning('评估结果未保存，请重新评估后再签发')
    return
  }
  if (!props.canReply) {
    ElMessage.warning('当前问诊状态不可签发检查申请单')
    return
  }
  if (selectedIds.value.length === 0) {
    ElMessage.warning('请至少勾选一项推荐检查；手动补选项不能替代推荐项')
    return
  }
  const names = (a.recommendedTests || [])
    .filter(t => selectedIds.value.includes(t.itemId))
    .map(t => t.itemName)
  if (manualExtras.value.length) {
    names.push(...manualExtras.value.map(m => m.itemName + '（医生手动补选）'))
  }
  const ids = allIssueIds.value
  try {
    await ElMessageBox.confirm(
      `将直接签发检查申请单，项目：${names.join('、')}。签发后患者端会看到该申请并可上传报告。`,
      '确认签发检查申请单',
      { confirmButtonText: '确认签发', cancelButtonText: '再看看', type: 'warning' },
    )
  } catch {
    return
  }
  issuing.value = true
  try {
    const order = await issueAssessmentOrder(a.assessmentId, ids)
    issuedOrder.value = order
    manualExtras.value = []
    manualDialogVisible.value = false
    ElMessage.success(`检查申请单 #${order.id} 已签发`)
    emit('issued', order)
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    issuing.value = false
  }
}

/**
 * 医生确认诊断：以当前编辑后的诊断/建议落库，作为处方门禁依据。
 */
async function confirmDiagnosis() {
  const a = assessment.value
  if (!a || a.assessmentId == null) {
    ElMessage.warning('评估结果未保存，请重新评估后再确认诊断')
    return
  }
  if (!props.canReply) {
    ElMessage.warning('当前问诊状态不可确认诊断')
    return
  }
  if (!diagnosisInput.value.trim()) {
    ElMessage.warning('请填写确认的诊断')
    return
  }
  try {
    await ElMessageBox.confirm(
      '确认后将保存医生诊断与处置建议，作为后续开具处方的门禁依据；同一评估只能确认一次。',
      '确认诊断',
      { confirmButtonText: '确认诊断', cancelButtonText: '再核对一下', type: 'warning' },
    )
  } catch {
    return
  }
  confirmingDiagnosis.value = true
  try {
    const rec = await confirmAssessmentDiagnosis(a.assessmentId, {
      diagnosis: diagnosisInput.value.trim(),
      advice: adviceInput.value.trim(),
    })
    confirmedDiagnosis.value = rec
    ElMessage.success('诊断已确认，可作为后续处方依据')
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    confirmingDiagnosis.value = false
  }
}

/** 在线处方创建成功后，立即更新“已有处方”列表 */
function onPrescriptionCreated(rx) {
  if (!rx) return
  existingPrescriptions.value = [
    rx,
    ...existingPrescriptions.value.filter(p => p.prescriptionNo !== rx.prescriptionNo),
  ]
}

/**
 * 进入问诊 / 患者新消息到达 / 切换问诊：先读取持久化的最新状态。
 * 评估仍然有效则直接恢复；过期或不存在时才调用模型。
 */
watch([() => props.consultId, () => props.autoKey], (vals, oldVals) => {
  const [cid, key] = vals
  const oldCid = oldVals ? oldVals[0] : null
  if (cid !== oldCid) {
    // 切换问诊：清空上一个问诊的界面状态
    assessment.value = null
    draft.value = ''
    error.value = ''
    issuedOrder.value = null
    selectedIds.value = []
    diagnosisInput.value = ''
    adviceInput.value = ''
    confirmedDiagnosis.value = null
    existingPrescriptions.value = []
    prescriptionDialogVisible.value = false
    resetManualSelection()
    clearPendingDraftSave()
    draftSaveStatus.value = ''
    lastAutoKey = key || 0
    pendingRefresh = false
    requestStateSync()
    return
  }
  if (key && key !== lastAutoKey) {
    lastAutoKey = key
    requestStateSync()
  }
}, { immediate: true })

/** 医生确认报告解读后：同步最新状态（已确认报告变化会识别为过期并自动重新评估） */
watch(() => props.refreshKey, () => {
  requestStateSync()
})

/** 离开页面时尽量保存待保存的回复草稿 */
onBeforeUnmount(() => {
  flushDraftSaveNow()
})
</script>

<template>
  <div class="assess-panel">
    <div class="ap-head">
      <div class="ap-title">
        <el-icon><MagicStick /></el-icon>
        <span>检查需求评估</span>
        <span v-if="assessment" class="ap-stage" :class="stageMeta.cls">{{ stageMeta.text }}</span>
      </div>
      <el-button text size="small" :loading="loading" @click="runAssess">
        <el-icon><Refresh /></el-icon>&nbsp;{{ assessment ? '重新评估' : '开始评估' }}
      </el-button>
    </div>

    <!-- 首次评估中（真实模型可能耗时数十秒） -->
    <div v-if="loading && !assessment" class="ap-loading">
      <div class="sk-line" style="width: 46%"></div>
      <div class="sk-line" style="width: 90%"></div>
      <div class="sk-line" style="width: 72%"></div>
      <div class="ap-loading-tip">正在结合对话、病历与临床指南评估是否需要检查…</div>
    </div>

    <!-- 评估失败 -->
    <div v-else-if="error" class="ap-error">
      <p>{{ error }}</p>
      <el-button size="small" @click="runAssess">重试</el-button>
    </div>

    <!-- 尚未评估 -->
    <div v-else-if="!assessment" class="ap-empty">
      <p>点击“开始评估”，基于当前问诊与临床指南判断是否需要检查，并生成患者回复草稿。</p>
    </div>

    <template v-else>
      <div v-if="assessment.guidelineAvailable === false" class="ap-no-guide">
        未检索到相关临床指南片段：本次不会推荐检查，也不会据此形成诊断草稿，请医生人工判断。
      </div>

      <!-- 危险信号 -->
      <div v-if="assessment.redFlags?.length" class="ap-redflags">
        <div class="ap-red-title">危险信号</div>
        <ul>
          <li v-for="(f, i) in assessment.redFlags" :key="i">{{ f }}</li>
        </ul>
      </div>

      <!-- 医生判断说明 -->
      <p v-if="assessment.doctorSummary" class="ap-summary">{{ assessment.doctorSummary }}</p>

      <!-- 鉴别假设 -->
      <section v-if="assessment.hypotheses?.length" class="ap-section">
        <div class="ap-sec-title">鉴别假设</div>
        <div v-for="(h, i) in assessment.hypotheses" :key="i" class="ap-hyp">
          <div class="ap-hyp-head">
            <span class="ap-hyp-name">{{ h.name }}</span>
            <span class="ap-likelihood">{{ likelihoodLabel(h.likelihood) }}</span>
          </div>
          <div v-if="h.supporting?.length || h.against?.length" class="ap-hyp-evi">
            <div v-for="(s, j) in h.supporting" :key="'s' + j" class="evi-sup">支持：{{ s }}</div>
            <div v-for="(s, j) in h.against" :key="'a' + j" class="evi-against">反对：{{ s }}</div>
          </div>
        </div>
      </section>

      <!-- 待补充信息 -->
      <section v-if="assessment.missingInfo?.length" class="ap-section">
        <div class="ap-sec-title">还需补充</div>
        <div class="ap-chips">
          <span v-for="(m, i) in assessment.missingInfo" :key="i" class="ap-chip">{{ m }}</span>
        </div>
      </section>

      <!-- 建议检查：医生勾选确认后直接签发申请单 -->
      <section v-if="assessment.recommendedTests?.length" class="ap-section">
        <div class="ap-sec-title">
          建议检查
          <span class="ap-hint">{{ issuedOrder ? '已签发申请单 #' + issuedOrder.id : '请勾选后确认签发（默认全选）' }}</span>
        </div>
        <el-checkbox-group
          v-model="selectedIds"
          :disabled="!canReply || !!issuedOrder || issuing"
          class="ap-test-group"
        >
          <div v-for="t in assessment.recommendedTests" :key="t.itemId" class="ap-test">
            <div class="ap-test-head">
              <el-checkbox :value="t.itemId" class="ap-test-check">{{ t.itemName }}</el-checkbox>
              <span class="ap-priority">{{ priorityLabel(t.priority) }}</span>
            </div>
            <div class="ap-test-meta">
              {{ t.category }} · {{ t.execRoom }}<template v-if="t.referencePrice != null"> · 参考价 ¥{{ t.referencePrice }}</template>
            </div>
            <p v-if="t.purpose" class="ap-test-line"><b>目的：</b>{{ t.purpose }}</p>
            <p v-if="t.targetHypotheses?.length" class="ap-test-line"><b>针对：</b>{{ t.targetHypotheses.join('、') }}</p>
            <p v-if="t.expectedImpact" class="ap-test-line"><b>结果影响：</b>{{ t.expectedImpact }}</p>
            <div class="ap-test-src">
              <span class="ap-evidence">{{ evidenceLabel(t.evidenceLevel) }}</span>
              <span v-for="sid in (t.sourceIds || [])" :key="sid" class="ap-src-chip" :title="sourceText(sid)">{{ sourceLabel(sid) }}</span>
            </div>
          </div>
        </el-checkbox-group>

        <!-- 医生手动补选（仅 RECOMMEND_TESTS 阶段、已有推荐时） -->
        <div v-if="manualExtras.length" class="ap-manual-list">
          <div class="ap-manual-head">
            医生手动补选（候选外）
            <span class="ap-hint">仅作补充，签发后标注为医生手动补选</span>
          </div>
          <div v-for="m in manualExtras" :key="m.itemId" class="ap-manual-item">
            <span class="ap-manual-name">{{ m.itemName }}</span>
            <span class="ap-manual-meta">{{ m.category }} · {{ m.execRoom }} · ¥{{ Number(m.referencePrice || 0).toFixed(2) }}</span>
            <el-button link type="danger" size="small" :disabled="issuing" @click="removeManualExtra(m.itemId)">移除</el-button>
          </div>
        </div>
        <div v-if="canAddManual" class="ap-manual-add">
          <el-button size="small" @click="openManualDialog">＋ 补选其他检查项目</el-button>
          <span class="ap-reply-tip">仅在建议检查阶段、已有推荐时可用；补选项来自 ACTIVE 目录</span>
        </div>

        <div class="ap-issue-row">
          <span class="ap-reply-tip">
            <template v-if="issuedOrder">已签发申请单 #{{ issuedOrder.id }}，等待患者上传报告</template>
            <template v-else-if="assessment.assessmentId == null">评估结果未保存，请重新评估后再签发</template>
            <template v-else>
              已选 {{ selectedIds.length }} / {{ assessment.recommendedTests.length }} 项推荐<template v-if="manualExtras.length"> + {{ manualExtras.length }} 项补选</template>
            </template>
          </span>
          <el-button
            type="primary"
            size="small"
            :loading="issuing"
            :disabled="!canIssue"
            @click="issueSelected"
          >
            确认并签发申请单
          </el-button>
        </div>
      </section>

      <!-- 本问诊已开具的在线处方（刷新后从持久化状态恢复） -->
      <section v-if="existingPrescriptions.length" class="ap-section">
        <div class="ap-sec-title">已开具处方<span class="ap-hint">本次就诊/问诊</span></div>
        <div v-for="p in existingPrescriptions" :key="p.prescriptionNo" class="ap-rx-row">
          <span class="ap-rx-no">{{ p.prescriptionNo }}</span>
          <span class="ap-rx-diag">{{ p.diagnosis }}</span>
        </div>
      </section>

      <!-- READY_DIAGNOSIS：医生审核/修改诊断与处置建议并确认，作为处方门禁依据 -->
      <section v-if="assessment.stage === 'READY_DIAGNOSIS'" class="ap-section">
        <template v-if="confirmedDiagnosis">
          <div class="ap-confirmed-badge">诊断已确认</div>
          <div class="ap-sec-title">确认诊断</div>
          <p class="ap-text pre-wrap">{{ confirmedDiagnosis.diagnosis }}</p>
          <div class="ap-sec-title ap-mt">处置建议</div>
          <p class="ap-text pre-wrap">{{ confirmedDiagnosis.advice || '（未填写）' }}</p>
          <div class="ap-rx-action">
            <el-button
              type="success"
              size="small"
              :disabled="!canReply || existingPrescriptions.length > 0"
              @click="prescriptionDialogVisible = true"
            >
              开具处方
            </el-button>
            <span class="ap-reply-tip">
              {{ existingPrescriptions.length ? '本次就诊/问诊已开具处方，请勿重复开具' : '诊断强制使用本次医生确认诊断' }}
            </span>
          </div>
          <div class="ap-confirm-time">确认时间 {{ formatConfirmTime(confirmedDiagnosis.createdAt) }}</div>
        </template>
        <template v-else>
          <div class="ap-sec-title">确认诊断<span class="ap-hint">请医生审核/修改后确认，确认后将作为处方审核依据</span></div>
          <el-input
            v-model="diagnosisInput"
            type="textarea"
            :rows="3"
            resize="vertical"
            maxlength="500"
            show-word-limit
            placeholder="请填写确认的诊断"
            :disabled="!canReply || confirmingDiagnosis"
          />
          <div class="ap-sec-title ap-mt">处置建议</div>
          <el-input
            v-model="adviceInput"
            type="textarea"
            :rows="3"
            resize="vertical"
            maxlength="1000"
            show-word-limit
            placeholder="治疗、护理、复诊等建议（可留空）"
            :disabled="!canReply || confirmingDiagnosis"
          />
          <div class="ap-reply-actions">
            <span class="ap-reply-tip">{{ canReply ? '确认后，处方门禁会以此诊断作为依据' : '当前问诊状态不可确认诊断' }}</span>
            <el-button
              type="primary"
              size="small"
              :loading="confirmingDiagnosis"
              :disabled="!canReply || !diagnosisInput.trim()"
              @click="confirmDiagnosis"
            >
              确认诊断
            </el-button>
          </div>
        </template>
      </section>

      <!-- 其他阶段：只读草稿（NO_TEST 可能带处置建议） -->
      <section v-else-if="assessment.diagnosisDraft || assessment.adviceDraft" class="ap-section">
        <template v-if="assessment.diagnosisDraft">
          <div class="ap-sec-title">初步诊断草稿<span class="ap-hint">需医生确认，不代表确诊</span></div>
          <p class="ap-text pre-wrap">{{ assessment.diagnosisDraft }}</p>
        </template>
        <template v-if="assessment.adviceDraft">
          <div class="ap-sec-title" :class="{ 'ap-mt': assessment.diagnosisDraft }">处置建议草稿</div>
          <p class="ap-text pre-wrap">{{ assessment.adviceDraft }}</p>
        </template>
      </section>

      <!-- 指南依据来源 -->
      <section v-if="assessment.sources?.length" class="ap-section">
        <div class="ap-sec-title">临床指南依据<span class="ap-hint">RAG 检索结果</span></div>
        <div v-for="s in assessment.sources" :key="s.sourceId" class="ap-source" :title="s.text">
          <span class="ap-src-id">{{ s.sourceId }}</span>
          <span class="ap-src-name">{{ s.documentName }}<template v-if="s.chunkTitle"> · {{ s.chunkTitle }}</template></span>
          <span class="ap-src-score">{{ scoreText(s.score) }}</span>
        </div>
      </section>

      <!-- 本次候选检查项目审计（检索召回清单，模型只能从这些候选中推荐） -->
      <section v-if="assessment.itemCandidates?.length" class="ap-section">
        <div class="ap-sec-title">
          本次候选检查项目
          <span class="ap-hint">共 {{ assessment.itemCandidates.length }} 项；模型只能从候选中推荐</span>
        </div>
        <details class="ap-candidates" open>
          <summary>查看候选及检索命中</summary>
          <div v-for="(c, i) in assessment.itemCandidates" :key="c.itemId" class="ap-cand-row">
            <span class="ap-cand-rank">{{ i + 1 }}</span>
            <span class="ap-cand-name">{{ c.itemName }}</span>
            <span class="ap-cand-score">综合 {{ c.score != null ? Number(c.score).toFixed(2) : '-' }}</span>
            <span v-if="c.matchedKeywords?.length" class="ap-cand-match">命中：{{ c.matchedKeywords.join('、') }}</span>
          </div>
        </details>
      </section>

      <!-- 系统/模型提示 -->
      <details v-if="assessment.warnings?.length" class="ap-warnings">
        <summary>提示与限制（{{ assessment.warnings.length }}）</summary>
        <ul>
          <li v-for="(w, i) in assessment.warnings" :key="i">{{ w }}</li>
        </ul>
      </details>

      <!-- 患者回复草稿审核发送 -->
      <section class="ap-section ap-reply">
        <div class="ap-sec-title">
          患者回复草稿<span class="ap-hint">AI 草稿，请审核后发送</span>
          <span v-if="draftSaveStatus" class="ap-draft-save" :class="'is-' + draftSaveStatus">
            {{ draftSaveText(draftSaveStatus) }}
          </span>
        </div>
        <el-input
          v-model="draft"
          type="textarea"
          :rows="8"
          resize="vertical"
          maxlength="2000"
          show-word-limit
          placeholder="AI 暂未给出患者回复草稿；如指南未覆盖或评估失败，请医生人工沟通或重新评估。"
          :disabled="!canReply || loading"
          @input="scheduleDraftSave"
          @blur="flushDraftSaveNow"
        />
        <div class="ap-reply-actions">
          <span class="ap-reply-tip">{{ canReply ? '修改确认后直接发送给患者' : '问诊未接诊或已关闭，暂不可发送' }}</span>
          <el-button
            type="success"
            size="small"
            :loading="sending"
            :disabled="!canReply || !draft.trim()"
            @click="sendDraft"
          >
            <el-icon class="el-icon--left"><Promotion /></el-icon>发送回复
          </el-button>
        </div>
      </section>

      <div v-if="assessment.assessedAt" class="ap-foot">
        评估时间 {{ assessment.assessedAt }} · 检查建议与草稿仅供医生参考，需医生确认
      </div>
    </template>

    <!-- 医生手动补选检查项目弹窗（候选外，仅 ACTIVE 目录） -->
    <el-dialog
      v-model="manualDialogVisible"
      title="补选检查项目（候选外）"
      width="700px"
      append-to-body
    >
      <div class="manual-dialog-tip">
        补选项来自 ACTIVE 检查目录，不属于本次检索候选；签发后会标注为“医生手动补选”。请至少保留一项本次推荐检查。
      </div>
      <el-input
        v-model="manualKeyword"
        placeholder="搜索项目名称 / 别名 / 场景 / 科室"
        clearable
        style="margin-bottom: 10px"
      />
      <div v-loading="manualOptionsLoading" class="manual-options">
        <el-checkbox-group v-model="manualSelectedIds">
          <div v-for="opt in filteredManualOptions" :key="opt.id" class="manual-option">
            <el-checkbox :value="opt.id">{{ opt.itemName }}</el-checkbox>
            <div class="manual-option-meta">
              {{ opt.category }} · {{ opt.execRoom }} · ¥{{ Number(opt.referencePrice || 0).toFixed(2) }}
            </div>
            <div class="manual-option-scene">{{ opt.aliases ? '别名：' + opt.aliases + '；' : '' }}场景：{{ opt.scene }}</div>
          </div>
        </el-checkbox-group>
        <div v-if="!manualOptionsLoading && !filteredManualOptions.length" class="manual-empty">没有可补选的 ACTIVE 检查项目</div>
      </div>
      <template #footer>
        <el-button @click="manualDialogVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!manualSelectedIds.length" @click="addManualExtras">
          加入已选（{{ manualSelectedIds.length }}）
        </el-button>
      </template>
    </el-dialog>

    <!-- 在线问诊开处方弹窗（诊断由医生确认诊断锁定，处方关联问诊与确认诊断） -->
    <OnlinePrescriptionDialog
      v-model="prescriptionDialogVisible"
      :consult-id="consultId"
      :confirmed-diagnosis="confirmedDiagnosis"
      @created="onPrescriptionCreated"
    />
  </div>
</template>

<style scoped>
.assess-panel {
  background: #f6f9ff;
  border: 1px solid #dbe7ff;
  border-radius: 10px;
  padding: 12px;
  margin: 10px 0;
  font-size: 13px;
  color: #334155;
}
.ap-head { display: flex; align-items: center; justify-content: space-between; gap: 6px; margin-bottom: 8px; }
.ap-title { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; font-size: 14px; font-weight: 700; color: #1a1a2e; }
.ap-title .el-icon { color: #1E7AE6; }
.ap-stage { font-size: 11px; font-weight: 500; padding: 1px 8px; border-radius: 100px; border: 1px solid transparent; }
.st-urgent { background: #fef2f2; color: #b91c1c; border-color: #fecaca; }
.st-tests { background: #fff7ed; color: #c2410c; border-color: #fed7aa; }
.st-ask { background: #eff6ff; color: #1d4ed8; border-color: #bfdbfe; }
.st-no { background: #f0fdf4; color: #15803d; border-color: #bbf7d0; }
.st-wait { background: #f5f3ff; color: #6d28d9; border-color: #ddd6fe; }
.st-ready { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.st-manual { background: #f1f5f9; color: #64748b; border-color: #e2e8f0; }
.ap-loading { padding: 6px 0 2px; }
.ap-loading-tip { margin-top: 8px; color: #64748b; font-size: 12px; line-height: 1.6; }
.sk-line { height: 10px; border-radius: 5px; margin-bottom: 8px; background: linear-gradient(90deg, #e9eff9 25%, #f5f8fd 37%, #e9eff9 63%); background-size: 400% 100%; animation: ap-shimmer 1.4s infinite; }
@keyframes ap-shimmer { 0% { background-position: 100% 0; } 100% { background-position: 0 0; } }
.ap-error { padding: 8px; background: #fef2f2; border: 1px solid #fecaca; border-radius: 8px; color: #b91c1c; line-height: 1.7; }
.ap-error p { margin-bottom: 6px; }
.ap-empty { color: #64748b; line-height: 1.7; padding: 2px 0; }
.ap-no-guide { background: #fff7ed; border: 1px solid #fed7aa; color: #9a3412; border-radius: 8px; padding: 8px 10px; line-height: 1.6; margin-bottom: 8px; font-size: 12px; }
.ap-redflags { background: #fef2f2; border: 1px solid #fecaca; border-radius: 8px; padding: 8px 10px; margin-bottom: 8px; }
.ap-red-title { font-weight: 700; color: #b91c1c; margin-bottom: 4px; }
.ap-redflags ul { margin: 0; padding-left: 16px; color: #7f1d1d; line-height: 1.65; }
.ap-summary { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 8px 10px; line-height: 1.7; color: #334155; margin-bottom: 8px; white-space: pre-wrap; }
.ap-section { margin-bottom: 10px; }
.ap-sec-title { font-size: 12px; font-weight: 700; color: #475569; margin-bottom: 5px; }
.ap-mt { margin-top: 8px; }
.ap-hint { font-weight: 400; color: #94a3b8; font-size: 11px; margin-left: 6px; }
.ap-hyp { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 7px 9px; margin-bottom: 6px; }
.ap-hyp-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.ap-hyp-name { font-weight: 600; color: #1e293b; }
.ap-likelihood { font-size: 11px; color: #64748b; white-space: nowrap; }
.ap-hyp-evi { margin-top: 4px; line-height: 1.6; font-size: 12px; }
.evi-sup { color: #15803d; }
.evi-against { color: #b45309; }
.ap-chips { display: flex; flex-wrap: wrap; gap: 5px; }
.ap-chip { background: #fff; border: 1px solid #e2e8f0; border-radius: 6px; padding: 3px 7px; font-size: 12px; line-height: 1.5; color: #475569; }
.ap-test-group { display: block; }
.ap-test { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 8px 10px; margin-bottom: 6px; }
.ap-test-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; margin-bottom: 3px; }
.ap-test-check { height: auto; margin-right: 0; align-items: flex-start; }
.ap-test-check :deep(.el-checkbox__input) { margin-top: 2px; }
.ap-test-check :deep(.el-checkbox__label) { font-weight: 700; color: #1e293b; line-height: 1.4; white-space: normal; }
.ap-issue-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 4px; }
.ap-priority { background: #eff6ff; color: #1d4ed8; border: 1px solid #bfdbfe; border-radius: 100px; padding: 1px 7px; font-size: 11px; white-space: nowrap; }
.ap-test-meta { color: #64748b; font-size: 12px; margin-bottom: 4px; }
.ap-test-line { margin: 2px 0; line-height: 1.65; font-size: 12.5px; }
.ap-test-line b { color: #475569; font-weight: 600; }
.ap-test-src { margin-top: 5px; display: flex; flex-wrap: wrap; align-items: center; gap: 5px; }
.ap-evidence { font-size: 11px; color: #6d28d9; }
.ap-src-chip { font-size: 11px; color: #1d4ed8; background: #eff6ff; border-radius: 4px; padding: 1px 5px; cursor: help; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ap-text { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 8px 10px; line-height: 1.7; margin: 0; }
.ap-confirmed-badge { display: inline-block; background: #ecfdf5; color: #047857; border: 1px solid #a7f3d0; border-radius: 100px; padding: 1px 9px; font-size: 12px; font-weight: 600; margin-bottom: 6px; }
.ap-confirm-time { color: #94a3b8; font-size: 11px; margin-top: 6px; }
.ap-rx-action { display: flex; align-items: center; gap: 8px; margin-top: 8px; }
.ap-rx-row { display: flex; align-items: center; gap: 8px; background: #fff; border: 1px solid #e6eefc; border-radius: 6px; padding: 5px 8px; margin-bottom: 4px; font-size: 12px; }
.ap-rx-no { color: #1d4ed8; font-weight: 600; white-space: nowrap; }
.ap-rx-diag { flex: 1; color: #475569; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pre-wrap { white-space: pre-wrap; }
.ap-source { display: flex; align-items: center; gap: 6px; background: #fff; border: 1px solid #e6eefc; border-radius: 6px; padding: 4px 7px; margin-bottom: 4px; font-size: 12px; line-height: 1.5; }
.ap-src-id { color: #1d4ed8; font-weight: 600; white-space: nowrap; }
.ap-src-name { flex: 1; color: #475569; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ap-src-score { color: #64748b; white-space: nowrap; }
.ap-warnings { margin: 0 0 10px; font-size: 12px; color: #64748b; line-height: 1.65; }
.ap-warnings summary { cursor: pointer; color: #475569; }
.ap-warnings ul { margin: 5px 0 0; padding-left: 16px; }
.ap-reply { background: #fff; border: 1px solid #dbeafe; border-radius: 8px; padding: 9px; }
.ap-reply-actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 7px; }
.ap-reply-tip { color: #64748b; font-size: 12px; line-height: 1.5; }
.ap-draft-save { margin-left: 8px; font-size: 11px; font-weight: 400; }
.ap-draft-save.is-saving { color: #94a3b8; }
.ap-draft-save.is-saved { color: #16a34a; }
.ap-draft-save.is-error { color: #dc2626; }
.ap-foot { margin-top: 2px; color: #94a3b8; font-size: 11px; line-height: 1.6; }
.ap-candidates { margin-top: 2px; }
.ap-candidates summary { cursor: pointer; color: #475569; font-size: 12px; margin-bottom: 4px; }
.ap-cand-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; background: #fff; border: 1px solid #e6eefc; border-radius: 6px; padding: 4px 7px; margin-bottom: 4px; font-size: 12px; line-height: 1.5; }
.ap-cand-rank { width: 18px; color: #94a3b8; font-size: 11px; text-align: right; }
.ap-cand-name { color: #1e293b; font-weight: 600; }
.ap-cand-score { color: #64748b; white-space: nowrap; }
.ap-cand-match { color: #1d4ed8; background: #eff6ff; border-radius: 4px; padding: 1px 5px; font-size: 11px; }
.ap-manual-list { background: #fff8f1; border: 1px dashed #f5c28b; border-radius: 8px; padding: 7px 9px; margin-top: 6px; }
.ap-manual-head { font-size: 12px; font-weight: 700; color: #9a5b13; margin-bottom: 4px; }
.ap-manual-item { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 3px 0; font-size: 12px; }
.ap-manual-name { font-weight: 600; color: #1e293b; }
.ap-manual-meta { color: #64748b; flex: 1; }
.ap-manual-add { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 6px 0 2px; }
.manual-dialog-tip { font-size: 12px; color: #64748b; background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 6px; padding: 7px 9px; margin-bottom: 10px; line-height: 1.6; }
.manual-options { max-height: 360px; overflow-y: auto; border: 1px solid #eef0f4; border-radius: 8px; padding: 6px; }
.manual-option { border-bottom: 1px dashed #eef0f4; padding: 7px 4px; }
.manual-option:last-child { border-bottom: none; }
.manual-option-meta { font-size: 12px; color: #64748b; margin: 2px 0 2px 24px; }
.manual-option-scene { font-size: 12px; color: #94a3b8; margin-left: 24px; line-height: 1.5; }
.manual-empty { text-align: center; color: #94a3b8; font-size: 12px; padding: 18px 0; }
</style>
