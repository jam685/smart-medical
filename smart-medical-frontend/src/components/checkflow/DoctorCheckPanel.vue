<script setup>
/**
 * 医生端「检查闭环」面板组件
 * 职责：查看 AI 建议的待签发申请单（签发/驳回）、查看报告 AI 解读（确认解读）、
 * 触发诊断完备性判断（信息不足给出缺失检查，信息充分给出诊断与处方建议）。
 * 数据来源：
 *   GET  /ai/check-flow/orders?consultId=     申请单列表
 *   POST /ai/check-flow/orders/{id}/issue     签发
 *   POST /ai/check-flow/orders/{id}/cancel    驳回
 *   GET  /ai/check-flow/reports?consultId=    报告列表（含 AI 解读）
 *   POST /ai/check-flow/reports/{id}/sign     确认解读
 *   POST /ai/check-flow/consult/{id}/readiness 诊断完备性判断
 */
import { ref, watch, onMounted, onUnmounted } from 'vue'
import { ElMessage } from 'element-plus'
import {
  listCheckOrders, issueCheckOrder, cancelCheckOrder,
  listCheckReports, signCheckReport, judgeCheckReadiness,
} from '@/api/checkflow'

const props = defineProps({
  /** 问诊记录 ID */
  consultId: { type: [Number, String], required: true },
  /** 外部刷新令牌：医生在评估面板签发申请单后递增，立即刷新申请单/报告 */
  refreshKey: { type: Number, default: 0 },
})
const emit = defineEmits(['signed'])

/** 申请单列表 */
const orders = ref([])
/** 报告列表 */
const reports = ref([])
/** AI 解读展开状态（key=报告ID；长文默认收起，点击展开） */
const expandedReports = ref({})
/** 超过该字符数或行数的解读默认折叠，避免一份报告占满侧栏 */
const LONG_ANALYSIS_CHARS = 260
const LONG_ANALYSIS_LINES = 6
/** 诊断完备性判断结果（null=未判断） */
const readiness = ref(null)
/** 判断中状态 */
const judging = ref(false)
/** 操作中状态（签发/驳回/确认解读） */
const actingId = ref(null)

/** 定时刷新句柄 */
let timer = null

/**
 * 申请单状态文案
 * @param {string} s 状态码
 */
function orderStatusText(s) {
  if (s === 'PENDING_CONFIRM') return 'AI 建议·待签发'
  if (s === 'ISSUED') return '已签发'
  if (s === 'DONE') return '报告已上传'
  return s || ''
}

/**
 * 报告解读状态文案
 * @param {string} s 状态码
 */
function reportStatusText(s) {
  if (s === 'ANALYZED') return 'AI 已解读·待确认'
  if (s === 'SIGNED') return '已确认解读'
  return '已上传'
}

/** 解读是否属于长文（需要折叠/展开控制） */
function isLongReport(report) {
  const text = report?.analyzeText || ''
  return text.length > LONG_ANALYSIS_CHARS || text.split('\n').length > LONG_ANALYSIS_LINES
}

/** 当前报告解读是否展开；长文默认收起 */
function isReportExpanded(report) {
  if (!isLongReport(report)) return true
  return !!expandedReports.value[report?.id]
}

/** 收起/展开某份报告的 AI 解读 */
function toggleReport(report) {
  const id = report?.id
  if (id == null) return
  expandedReports.value = { ...expandedReports.value, [id]: !expandedReports.value[id] }
}

/**
 * 解析申请单项目明细 JSON
 * @param {string|Array} itemIds 明细 JSON
 * @returns {Array} 项目列表
 */
function parseItems(itemIds) {
  if (!itemIds) return []
  try {
    const arr = typeof itemIds === 'string' ? JSON.parse(itemIds) : itemIds
    return Array.isArray(arr) ? arr : []
  } catch {
    return []
  }
}

/**
 * 申请单检查项目：优先使用按项目明细（含项目行 ID 与报告状态），旧数据回退 itemIds JSON。
 */
function orderItems(order) {
  if (Array.isArray(order.items) && order.items.length) return order.items
  return parseItems(order.itemIds).map(item => ({ ...item, id: null, status: 'PENDING' }))
}

/** 项目状态文案 */
function itemStatusText(s) {
  if (s === 'REPORTED') return '已上传报告'
  return '待上传报告'
}

/** 报告对应的检查项目名称 */
function reportItemName(report) {
  if (report.checkOrderItemId == null) return ''
  for (const o of orders.value) {
    for (const item of (o.items || [])) {
      if (item.id === report.checkOrderItemId) return item.itemName
    }
  }
  return ''
}

/**
 * 加载申请单与报告
 */
async function load() {
  try {
    const [o, r] = await Promise.all([
      listCheckOrders(props.consultId),
      listCheckReports(props.consultId),
    ])
    orders.value = o || []
    reports.value = r || []
  } catch {
    // 失败提示由拦截器统一处理
  }
}

/**
 * 签发申请单
 * @param {object} order 申请单
 */
async function onIssue(order) {
  actingId.value = order.id
  try {
    await issueCheckOrder(order.id)
    ElMessage.success('检查申请单已签发')
    await load()
  } catch (e) {
    ElMessage.error(e?.message || '签发失败')
  } finally {
    actingId.value = null
  }
}

/**
 * 驳回申请单
 * @param {object} order 申请单
 */
async function onCancel(order) {
  actingId.value = order.id
  try {
    await cancelCheckOrder(order.id)
    ElMessage.success('已驳回 AI 建议')
    await load()
  } catch (e) {
    ElMessage.error(e?.message || '驳回失败')
  } finally {
    actingId.value = null
  }
}

/**
 * 确认解读报告
 * @param {object} report 报告
 */
async function onSign(report) {
  actingId.value = 'r' + report.id
  try {
    await signCheckReport(report.id)
    ElMessage.success('已确认解读，报告可作为诊断依据；正在重新评估')
    await load()
    // 通知父页面：医生已确认解读，自动触发检查评估重新评估
    emit('signed', report)
  } catch (e) {
    ElMessage.error(e?.message || '确认失败')
  } finally {
    actingId.value = null
  }
}

/**
 * 触发诊断完备性判断
 */
async function onJudge() {
  judging.value = true
  readiness.value = null
  try {
    readiness.value = await judgeCheckReadiness(props.consultId)
  } catch (e) {
    ElMessage.error(e?.message || '判断失败')
  } finally {
    judging.value = false
  }
}

/** 外部（如检查评估面板签发申请单）要求立即刷新 */
watch(() => props.refreshKey, () => {
  load()
})

onMounted(() => {
  load()
  // 每 15 秒刷新，患者上传报告后自动可见
  timer = setInterval(load, 15000)
})

onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <div class="doc-check-panel">
    <div class="dcp-title">检查闭环</div>

    <!-- 申请单列表 -->
    <div v-for="order in orders" :key="order.id" class="dcp-order">
      <div class="dcp-order-head">
        <span class="dcp-order-no">申请单 #{{ order.id }}</span>
        <span class="dcp-status" :class="'st-' + order.status.toLowerCase()">{{ orderStatusText(order.status) }}</span>
      </div>
      <div class="dcp-items">
        <div v-for="item in orderItems(order)" :key="item.id != null ? item.id : item.itemId" class="dcp-item">
          <span>{{ item.itemName }}（¥{{ item.price }}）</span>
          <span class="dcp-item-status" :class="'st-' + String(item.status || 'PENDING').toLowerCase()">
            {{ itemStatusText(item.status) }}
          </span>
        </div>
      </div>
      <div v-if="order.aiReason" class="dcp-reason">{{ order.aiReason }}</div>
      <div v-if="order.status === 'PENDING_CONFIRM'" class="dcp-actions">
        <el-button size="small" type="primary" :loading="actingId === order.id" @click="onIssue(order)">签发</el-button>
        <el-button size="small" :disabled="actingId === order.id" @click="onCancel(order)">驳回</el-button>
      </div>
    </div>

    <!-- 报告与 AI 解读 -->
    <div v-for="report in reports" :key="report.id" class="dcp-report">
      <div class="dcp-report-head">
        <span class="dcp-report-no">报告 #{{ report.id }}<template v-if="reportItemName(report)"> · {{ reportItemName(report) }}</template></span>
        <span class="dcp-status" :class="'st-' + (report.analyzeStatus || '').toLowerCase()">{{ reportStatusText(report.analyzeStatus) }}</span>
      </div>
      <el-image
        v-if="report.imageUrl"
        :src="report.imageUrl"
        :preview-src-list="[report.imageUrl]"
        fit="cover"
        class="dcp-report-img"
        preview-teleported
      />
      <div v-if="report.analyzeText" class="dcp-analyze">
        <div class="dcp-analyze-head">
          <div class="dcp-analyze-label">AI 解读（需医生确认）</div>
          <el-button
            v-if="isLongReport(report) && isReportExpanded(report)"
            link
            type="primary"
            size="small"
            @click="toggleReport(report)"
          >收起解读</el-button>
        </div>
        <div
          class="dcp-analyze-text"
          :class="{ 'is-collapsed': isLongReport(report) && !isReportExpanded(report) }"
        >{{ report.analyzeText }}</div>
        <div v-if="isLongReport(report) && !isReportExpanded(report)" class="dcp-analyze-more">
          <span class="dcp-analyze-fade-tip">解读较长，已收起</span>
          <el-button link type="primary" size="small" @click="toggleReport(report)">展开全文</el-button>
        </div>
      </div>
      <div v-if="report.analyzeStatus === 'ANALYZED'" class="dcp-actions">
        <el-button size="small" type="success" :loading="actingId === 'r' + report.id" @click="onSign(report)">确认解读</el-button>
      </div>
    </div>

    <!-- 诊断完备性判断 -->
    <div class="dcp-judge">
      <el-button type="primary" size="small" :loading="judging" @click="onJudge">诊断完备性判断</el-button>
      <div v-if="readiness" class="dcp-readiness" :class="readiness.canDiagnose ? 'rd-ok' : 'rd-more'">
        <template v-if="readiness.canDiagnose">
          <div class="rd-title">信息充分，可给出初步诊断建议</div>
          <div class="rd-block"><b>诊断建议：</b>{{ readiness.diagnosisDraft }}</div>
          <div class="rd-block"><b>处方建议：</b>{{ readiness.prescriptionAdvice }}</div>
          <div class="rd-block"><b>注意事项：</b>{{ readiness.notes }}</div>
        </template>
        <template v-else>
          <div class="rd-title">信息不足，暂不能诊断</div>
          <div class="rd-block"><b>缺失信息：</b>{{ readiness.missing }}</div>
          <div v-if="readiness.nextItems && readiness.nextItems.length" class="rd-block">
            <b>建议补充检查：</b>{{ readiness.nextItems.join('、') }}
          </div>
          <div class="rd-block"><b>提示：</b>{{ readiness.notes }}</div>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.doc-check-panel {
  background: #f6f9ff;
  border: 1px solid #dbe7ff;
  border-radius: 10px;
  padding: 12px;
  margin: 10px 0;
  font-size: 13px;
}
.dcp-title { font-size: 14px; font-weight: 700; color: #1a1a2e; margin-bottom: 8px; }
.dcp-order, .dcp-report { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 10px; margin-bottom: 8px; }
.dcp-order-head, .dcp-report-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; }
.dcp-order-no, .dcp-report-no { font-weight: 600; color: #334155; }
.dcp-status { font-size: 12px; padding: 1px 8px; border-radius: 100px; border: 1px solid transparent; }
.st-pending_confirm { background: #fff7ed; color: #c2410c; border-color: #fed7aa; }
.st-issued { background: #eff6ff; color: #1d4ed8; border-color: #bfdbfe; }
.st-done, .st-signed { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.st-analyzed { background: #f5f3ff; color: #6d28d9; border-color: #ddd6fe; }
.st-uploaded { background: #f1f5f9; color: #64748b; border-color: #e2e8f0; }
.dcp-items { display: flex; flex-direction: column; gap: 6px; }
.dcp-item { display: flex; align-items: center; justify-content: space-between; gap: 8px; background: #f2f8ff; border: 1px solid #c7dfff; border-radius: 6px; padding: 4px 8px; font-size: 12px; color: #1e293b; }
.dcp-item-status { font-size: 11px; padding: 1px 6px; border-radius: 100px; border: 1px solid transparent; white-space: nowrap; }
.st-pending { background: #fff7ed; color: #c2410c; border-color: #fed7aa; }
.st-reported { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.dcp-reason { font-size: 12px; color: #64748b; margin-top: 6px; }
.dcp-actions { margin-top: 8px; display: flex; gap: 6px; }
.dcp-report-img { width: 90px; height: 110px; border-radius: 6px; border: 1px solid #e8f1fc; cursor: zoom-in; }
.dcp-analyze { margin-top: 8px; background: #fafaff; border-radius: 6px; padding: 8px; }
.dcp-analyze-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 4px; }
.dcp-analyze-label { font-size: 12px; font-weight: 600; color: #6d28d9; }
.dcp-analyze-text { position: relative; color: #334155; line-height: 1.7; white-space: pre-wrap; }
.dcp-analyze-text.is-collapsed { max-height: 6.8em; overflow: hidden; }
.dcp-analyze-text.is-collapsed::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  height: 2.2em;
  background: linear-gradient(to bottom, rgba(250, 250, 255, 0), #fafaff);
  pointer-events: none;
}
.dcp-analyze-more { display: flex; align-items: center; justify-content: flex-end; gap: 8px; margin-top: 2px; }
.dcp-analyze-fade-tip { font-size: 11px; color: #94a3b8; }
.dcp-judge { margin-top: 10px; }
.dcp-readiness { margin-top: 8px; border-radius: 8px; padding: 10px; }
.rd-ok { background: #ecfdf5; border: 1px solid #a7f3d0; }
.rd-more { background: #fff7ed; border: 1px solid #fed7aa; }
.rd-title { font-weight: 700; color: #1a1a2e; margin-bottom: 6px; }
.rd-block { line-height: 1.8; color: #334155; margin-top: 2px; }
</style>
