<script setup>
/**
 * 患者端「检查闭环」卡片组件
 * 职责：展示医生签发的检查申请单（项目/检查室/价格/状态），
 * 按已签发申请单上传检查报告图片，展示 AI 多模态解读结果。
 * 数据来源：
 *   GET  /ai/check-flow/orders?consultId=
 *   GET  /ai/check-flow/reports?consultId=
 *   POST /ai/check-flow/reports/upload
 */
import { ref, onMounted, onUnmounted } from 'vue'
import { ElMessage } from 'element-plus'
import { listCheckOrders, listCheckReports, uploadCheckReport } from '@/api/checkflow'

const props = defineProps({
  /** 问诊记录 ID */
  consultId: { type: [Number, String], required: true },
})

/** 申请单列表 */
const orders = ref([])
/** 报告列表 */
const reports = ref([])
/** 上传中状态（key=申请单ID-项目ID） */
const uploadingKey = ref(null)
/** 整个「检查与报告」区块是否最小化（默认展开，可一键收起） */
const sectionCollapsed = ref(false)
/** AI 解读展开状态（key=报告ID；长文默认收起，点击展开） */
const expandedReports = ref({})
/** 超过该字符数或行数的解读默认折叠，避免一份报告占满整屏 */
const LONG_ANALYSIS_CHARS = 260
const LONG_ANALYSIS_LINES = 6

/** 定时刷新句柄 */
let timer = null

/**
 * 申请单状态文案
 * @param {string} s 状态码
 */
function orderStatusText(s) {
  if (s === 'PENDING_CONFIRM') return '待医生签发'
  if (s === 'ISSUED') return '已签发·待检查'
  if (s === 'DONE') return '报告已上传'
  return s || ''
}

/**
 * 报告解读状态文案
 * @param {string} s 状态码
 */
function reportStatusText(s) {
  if (s === 'ANALYZED') return 'AI 已解读·待医生确认'
  if (s === 'SIGNED') return '医生已确认解读'
  return '已上传·待解读'
}

/**
 * 申请单检查项目列表：优先使用后端返回的按项目明细（含项目行 ID 与上传状态），
 * 兼容旧数据时回退到 itemIds JSON（此时无项目行 ID，由后端在唯一项目时推断）。
 * @param {object} order 申请单
 * @returns {Array} 项目列表
 */
function orderItems(order) {
  if (Array.isArray(order.items) && order.items.length) return order.items
  if (!order.itemIds) return []
  try {
    const arr = typeof order.itemIds === 'string' ? JSON.parse(order.itemIds) : order.itemIds
    return Array.isArray(arr) ? arr.map(item => ({ ...item, id: null, status: 'PENDING' })) : []
  } catch {
    return []
  }
}

/** 项目状态文案 */
function itemStatusText(s) {
  if (s === 'REPORTED') return '已上传报告'
  return '待上传报告'
}

/** 上传状态 key：申请单 ID + 申请单项目行 ID */
function itemUploadKey(order, item) {
  return `${order.id}-${item.id != null ? item.id : item.itemId}`
}

/** 收起/展开整个「检查与报告」区块 */
function toggleSection() {
  sectionCollapsed.value = !sectionCollapsed.value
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
 * 加载申请单与报告（进入页面与轮询复用）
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
    // 失败提示由 axios 拦截器统一处理
  }
}

/**
 * 上传报告：选中图片后调用后端（自动触发 AI 解读）
 * @param {Event} e 文件选择事件
 * @param {object} order 申请单
 * @param {object} item 申请单项目（可为旧数据回退项，此时无 id）
 */
async function onUploadReport(e, order, item) {
  const file = e.target.files && e.target.files[0]
  e.target.value = ''
  if (!file) return
  const key = itemUploadKey(order, item)
  uploadingKey.value = key
  try {
    const result = await uploadCheckReport(props.consultId, order.id, file, item.id ?? undefined)
    let msg = result.analyzeStatus === 'ANALYZED' ? '报告上传成功，AI 已解读' : '报告上传成功（AI 解读失败，等待医生人工查看）'
    if (result.allItemsReported === false) {
      msg += `，还有 ${result.pendingItemCount} 项检查待上传报告`
    }
    ElMessage.success(msg)
    await load()
  } catch (err) {
    // 失败提示由拦截器统一处理
  } finally {
    uploadingKey.value = null
  }
}

onMounted(() => {
  load()
  // 每 15 秒刷新，医生签发后患者侧自动可见
  timer = setInterval(load, 15000)
})

onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <div v-if="orders.length > 0 || reports.length > 0" class="check-flow-card">
    <div class="cf-head">
      <div class="cf-title">
        检查与报告
        <span class="cf-summary">{{ orders.length }} 张申请单 · {{ reports.length }} 份报告</span>
      </div>
      <el-button
        link
        type="primary"
        size="small"
        class="cf-section-toggle"
        :aria-expanded="!sectionCollapsed"
        @click="toggleSection"
      >{{ sectionCollapsed ? '展开' : '收起' }}</el-button>
    </div>
    <div v-if="sectionCollapsed" class="cf-collapsed-tip">已最小化，点击右上角「展开」查看检查申请单与报告</div>

    <div v-show="!sectionCollapsed" class="cf-body">
    <!-- 检查申请单列表 -->
    <div v-for="order in orders" :key="order.id" class="cf-order">
      <div class="cf-order-head">
        <span class="cf-order-no">检查申请单 #{{ order.id }}</span>
        <span class="cf-status" :class="'st-' + order.status.toLowerCase()">{{ orderStatusText(order.status) }}</span>
      </div>
      <div class="cf-items">
        <div v-for="item in orderItems(order)" :key="item.id != null ? item.id : item.itemId" class="cf-item">
          <div class="cf-item-main">
            <span class="cf-item-name">{{ item.itemName }}</span>
            <span class="cf-item-meta">参考价 ¥{{ item.price }}</span>
            <span class="cf-item-status" :class="'st-' + String(item.status || 'PENDING').toLowerCase()">
              {{ itemStatusText(item.status) }}
            </span>
          </div>
          <!-- 已签发申请单：每个检查项目分别上传报告；同一申请单未完成前可补传 -->
          <label v-if="order.status === 'ISSUED'" class="cf-upload-link" :class="{ 'is-uploading': uploadingKey === itemUploadKey(order, item) }">
            <input
              type="file"
              accept="image/*"
              class="cf-file-hidden"
              :disabled="uploadingKey === itemUploadKey(order, item)"
              @change="onUploadReport($event, order, item)"
            />
            {{ uploadingKey === itemUploadKey(order, item) ? '上传中…' : (item.status === 'REPORTED' ? '补传报告' : '上传报告') }}
          </label>
        </div>
      </div>
      <div v-if="order.aiReason" class="cf-reason">AI 建议理由：{{ order.aiReason }}</div>
      <div v-if="order.status === 'ISSUED'" class="cf-upload-tip">
        每个检查项目分别上传报告图片；所有项目都有报告后本轮申请完成（同一项目可补传）。
      </div>
    </div>

    <!-- 报告与 AI 解读列表 -->
    <div v-for="report in reports" :key="report.id" class="cf-report">
      <div class="cf-report-head">
        <span class="cf-report-no">报告 #{{ report.id }}<template v-if="reportItemName(report)"> · {{ reportItemName(report) }}</template></span>
        <span class="cf-status" :class="'st-' + (report.analyzeStatus || '').toLowerCase()">{{ reportStatusText(report.analyzeStatus) }}</span>
      </div>
      <el-image
        v-if="report.imageUrl"
        :src="report.imageUrl"
        :preview-src-list="[report.imageUrl]"
        fit="cover"
        class="cf-report-img"
        preview-teleported
      />
      <div v-if="report.analyzeText" class="cf-analyze">
        <div class="cf-analyze-head">
          <div class="cf-analyze-label">AI 解读（仅供参考，以医生确认为准）</div>
          <el-button
            v-if="isLongReport(report) && isReportExpanded(report)"
            link
            type="primary"
            size="small"
            @click="toggleReport(report)"
          >收起解读</el-button>
        </div>
        <div
          class="cf-analyze-text"
          :class="{ 'is-collapsed': isLongReport(report) && !isReportExpanded(report) }"
        >{{ report.analyzeText }}</div>
        <div v-if="isLongReport(report) && !isReportExpanded(report)" class="cf-analyze-more">
          <span class="cf-analyze-fade-tip">解读较长，已收起</span>
          <el-button link type="primary" size="small" @click="toggleReport(report)">展开全文</el-button>
        </div>
      </div>
    </div>
    </div>
  </div>
</template>

<style scoped>
.check-flow-card {
  background: #f6f9ff;
  border: 1px solid #dbe7ff;
  border-radius: 10px;
  padding: 12px;
  margin: 10px 0;
}
.cf-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px; }
.cf-title { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 14px; font-weight: 700; color: #1a1a2e; margin-bottom: 0; }
.cf-summary { font-size: 12px; font-weight: 400; color: #64748b; }
.cf-section-toggle { flex-shrink: 0; }
.cf-collapsed-tip { font-size: 12px; color: #94a3b8; background: #fff; border: 1px dashed #dbe7ff; border-radius: 6px; padding: 7px 9px; line-height: 1.5; }
.cf-order { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 10px; margin-bottom: 8px; }
.cf-order-head, .cf-report-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; }
.cf-order-no, .cf-report-no { font-size: 13px; font-weight: 600; color: #334155; }
.cf-status { font-size: 12px; padding: 1px 8px; border-radius: 100px; border: 1px solid transparent; }
.st-pending_confirm { background: #fff7ed; color: #c2410c; border-color: #fed7aa; }
.st-issued { background: #eff6ff; color: #1d4ed8; border-color: #bfdbfe; }
.st-done, .st-signed { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.st-analyzed { background: #f5f3ff; color: #6d28d9; border-color: #ddd6fe; }
.st-uploaded { background: #f1f5f9; color: #64748b; border-color: #e2e8f0; }
.cf-items { display: flex; flex-direction: column; gap: 6px; }
.cf-item { display: flex; align-items: center; justify-content: space-between; gap: 8px; background: #f2f8ff; border: 1px solid #c7dfff; border-radius: 6px; padding: 5px 8px; font-size: 12px; color: #1e293b; }
.cf-item-main { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; min-width: 0; }
.cf-item-meta { color: #64748b; }
.cf-item-status { font-size: 11px; padding: 1px 6px; border-radius: 100px; border: 1px solid transparent; }
.st-pending { background: #fff7ed; color: #c2410c; border-color: #fed7aa; }
.st-reported { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.cf-reason { font-size: 12px; color: #64748b; margin-top: 6px; }
.cf-upload-link { color: #1E7AE6; cursor: pointer; white-space: nowrap; font-size: 12px; }
.cf-upload-link.is-uploading { opacity: .6; cursor: default; }
.cf-file-hidden { display: none; }
.cf-upload-tip { margin-top: 6px; color: #94a3b8; font-size: 12px; line-height: 1.5; }
.cf-report { background: #fff; border: 1px solid #e6eefc; border-radius: 8px; padding: 10px; margin-bottom: 8px; }
.cf-report-img { width: 90px; height: 110px; border-radius: 6px; border: 1px solid #e8f1fc; cursor: zoom-in; }
.cf-analyze { margin-top: 8px; background: #fafaff; border-radius: 6px; padding: 8px; }
.cf-analyze-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 4px; }
.cf-analyze-label { font-size: 12px; font-weight: 600; color: #6d28d9; }
.cf-analyze-text { position: relative; font-size: 13px; color: #334155; line-height: 1.7; white-space: pre-wrap; }
.cf-analyze-text.is-collapsed { max-height: 6.8em; overflow: hidden; }
.cf-analyze-text.is-collapsed::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  height: 2.2em;
  background: linear-gradient(to bottom, rgba(250, 250, 255, 0), #fafaff);
  pointer-events: none;
}
.cf-analyze-more { display: flex; align-items: center; justify-content: flex-end; gap: 8px; margin-top: 2px; }
.cf-analyze-fade-tip { font-size: 11px; color: #94a3b8; }
</style>
