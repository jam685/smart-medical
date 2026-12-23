<template>
  <div class="preconsult-page">
    <!-- 页头 -->
    <div class="page-head">
      <h2>智能预问诊</h2>
      <p>挂号前先和 AI 聊聊症状，它会帮你梳理病情并引导挂号（仅做采集与引导，不诊断、不开方）</p>
    </div>

    <div class="consult-grid" :class="{ 'history-collapsed': historyCollapsed }">
      <!-- 左：历史会话列表（可收起为最小化卡片，列表较长时内部滚动） -->
      <div class="card session-card" :class="{ 'is-collapsed': historyCollapsed }" v-loading="sessionsLoading">
        <div class="card-title">
          <h3>
            历史会话
            <span v-if="sessions.length" class="session-count">{{ sessions.length }}</span>
          </h3>
          <div class="title-actions">
            <el-button v-if="!historyCollapsed" size="small" type="primary" plain @click="startNewSession">＋ 新会话</el-button>
            <el-button size="small" plain class="collapse-btn" :title="historyCollapsed ? '展开历史会话' : '收起历史会话'" @click="historyCollapsed = !historyCollapsed">
              {{ historyCollapsed ? '展开' : '收起' }}
            </el-button>
          </div>
        </div>
        <div v-show="!historyCollapsed" class="session-list">
          <div v-if="sessions.length === 0" class="empty">暂无预问诊记录</div>
          <div
            v-for="s in sessions"
            :key="s.sessionId"
            class="session-item"
            :class="{ active: s.sessionId === currentSessionId }"
            @click="openSession(s.sessionId)"
          >
            <div class="session-text" :title="s.lastContent || '（图片消息）'">{{ s.lastContent || '（图片消息）' }}</div>
            <div class="session-time">{{ formatTime(s.lastTime) }}</div>
          </div>
        </div>
      </div>

      <!-- 右：对话窗口 -->
      <div class="card chat-card">
        <div ref="msgBoxRef" class="msg-box">
          <div v-if="messages.length === 0" class="chat-empty">
            <div class="robot-icon">🤖</div>
            <p>您好，我是智能预问诊助手</p>
            <p>描述一下您的不适症状，我会帮您梳理并引导挂号。</p>
            <div class="quick-chips">
              <button class="chip" @click="quickAsk('最近老是咳嗽，还有点发热，该挂什么科？')">咳嗽发热怎么办</button>
              <button class="chip" @click="quickAsk('最近觉得口渴多尿，会不会是血糖问题？')">口渴多尿</button>
              <button class="chip" @click="quickAsk('经常心慌胸痛，想了解一下挂什么科室')">心慌胸痛</button>
            </div>
          </div>
          <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.sender === 'AI' ? 'msg-ai' : 'msg-me'">
            <div class="avatar">{{ m.sender === 'AI' ? 'AI' : '我' }}</div>
            <div class="bubble">
              <div v-if="m.imageUrl" class="msg-img">
                <img :src="m.imageUrl" alt="图片" />
              </div>
              <div v-if="m.content" class="msg-content">{{ m.content }}</div>
              <div v-else-if="m.sender === 'AI' && m.typing" class="msg-content typing">AI 正在输入…</div>
              <div v-if="m.deptTag" class="dept-tag">建议科室：{{ m.deptTag }}</div>
              <!-- 结构化卡片：挂号成功卡 / 就诊进度卡（实时 done 与历史回放共用） -->
              <div v-if="m.card" class="ai-card">
                <template v-if="m.card.type === 'APPOINTMENT'">
                  <div class="ai-card-head" :class="{ 'is-unpaid': m.card.payStatus === 'UNPAID', 'is-cancelled': m.card.payStatus === 'CANCELLED' }">
                    <span class="ai-card-dot"></span>{{ m.card.payStatus === 'UNPAID' ? '挂号待支付' : (m.card.payStatus === 'CANCELLED' ? '挂号已取消' : '挂号成功') }}
                  </div>
                  <div class="ai-card-body">
                    <div class="ai-row"><span class="ai-k">医生</span><span class="ai-v">{{ m.card.doctorName }}</span></div>
                    <div class="ai-row"><span class="ai-k">科室</span><span class="ai-v">{{ m.card.department }}</span></div>
                    <div class="ai-row"><span class="ai-k">单号</span><span class="ai-v">{{ m.card.appointmentNo }}</span></div>
                    <div class="ai-row"><span class="ai-k">时间</span><span class="ai-v">{{ m.card.appointmentTime }}</span></div>
                    <div v-if="m.card.queueNo" class="ai-row"><span class="ai-k">序号</span><span class="ai-v">第 {{ m.card.queueNo }} 号</span></div>
                    <div class="ai-row"><span class="ai-k">挂号费</span><span class="ai-v pay-fee">¥{{ m.card.fee ?? '--' }}</span></div>
                  </div>
                  <div class="ai-card-actions">
                    <el-button v-if="m.card.payStatus === 'UNPAID'" size="small" type="primary" @click="go(`/patient/appointments/${m.card.appointmentNo}/pay`)">去支付</el-button>
                    <el-button size="small" :type="m.card.payStatus === 'UNPAID' ? 'default' : 'primary'" @click="go('/patient/appointments')">查看我的挂号</el-button>
                  </div>
                </template>
                <template v-else-if="m.card.type === 'PROGRESS'">
                  <div class="ai-card-head"><span class="ai-card-dot"></span>就诊进度</div>
                  <div v-for="v in m.card.visits" :key="v.id" class="visit-item">
                    <div class="visit-top">
                      <span class="visit-dept">{{ v.department }}</span>
                      <span class="visit-status" :class="statusClass(v.status)">{{ v.statusDesc }}</span>
                    </div>
                    <div class="ai-row"><span class="ai-k">医生</span><span class="ai-v">{{ v.doctorName }}<template v-if="v.doctorTitle">（{{ v.doctorTitle }}）</template></span></div>
                    <div class="ai-row"><span class="ai-k">时间</span><span class="ai-v">{{ v.appointmentTime || '—' }}</span></div>
                    <div class="ai-row"><span class="ai-k">单号</span><span class="ai-v">{{ v.orderNo || '—' }}</span></div>
                    <div class="ai-row"><span class="ai-k">进度</span><span class="ai-v">{{ v.currentNode }}<template v-if="v.nextNode"> → {{ v.nextNode }}</template></span></div>
                    <div class="ai-card-actions">
                      <el-button size="small" @click="go(`/patient/visits/${v.id}`)">查看详情</el-button>
                    </div>
                  </div>
                </template>
                <template v-else-if="m.card.type === 'REPORT'">
                  <div class="ai-card-head"><span class="ai-card-dot"></span>我的报告</div>
                  <div v-for="r in m.card.reports" :key="'r' + r.id" class="visit-item">
                    <div class="visit-top">
                      <span class="visit-dept">{{ r.reportType }}</span>
                      <span class="visit-status" :class="reportStatusClass(r.status)">{{ r.statusDesc }}</span>
                    </div>
                    <div class="report-body">
                      <el-image
                        v-if="r.imageUrl"
                        :src="r.imageUrl"
                        :preview-src-list="[r.imageUrl]"
                        fit="cover"
                        preview-teleported
                        class="report-thumb"
                      >
                        <template #error>
                          <div class="report-thumb-ph">
                            <svg viewBox="0 0 24 24" fill="none">
                              <rect x="4" y="3" width="16" height="18" rx="2" stroke="currentColor" stroke-width="1.6"/>
                              <path d="M8 8h8M8 12h8M8 16h5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/>
                            </svg>
                          </div>
                        </template>
                      </el-image>
                      <div class="report-info">
                        <div class="ai-row"><span class="ai-k">出具时间</span><span class="ai-v">{{ r.createdAt || '—' }}</span></div>
                        <div v-if="r.imageMeta" class="ai-row"><span class="ai-k">内容摘要</span><span class="ai-v">{{ r.imageMeta }}</span></div>
                      </div>
                    </div>
                    <div class="ai-card-actions">
                      <el-button size="small" @click="go(`/patient/reports/${r.id}`)">查看报告</el-button>
                    </div>
                  </div>
                  <div v-for="p in m.card.prescriptions" :key="'p' + p.id" class="visit-item">
                    <div class="visit-top">
                      <span class="visit-dept">{{ p.diagnosis || '处方' }}</span>
                      <span class="visit-status st-finished">已开具</span>
                    </div>
                    <div class="ai-row"><span class="ai-k">开方医生</span><span class="ai-v">{{ p.doctorName }}<template v-if="p.department">（{{ p.department }}）</template></span></div>
                    <div class="ai-row"><span class="ai-k">开方时间</span><span class="ai-v">{{ p.createdAt || '—' }}</span></div>
                    <div v-if="p.drugNames && p.drugNames.length" class="ai-row"><span class="ai-k">药品</span><span class="ai-v">{{ p.drugNames.join('、') }}</span></div>
                    <div class="ai-card-actions">
                      <el-button size="small" @click="go(`/patient/prescriptions/${p.visitId}`)">查看处方</el-button>
                    </div>
                  </div>
                  <div v-if="!hasReportItems(m.card)" class="ai-row"><span class="ai-k">提示</span><span class="ai-v">暂无报告或处方记录</span></div>
                </template>
              </div>
              <div class="msg-time">{{ formatTime(m.createdAt) }}</div>
            </div>
          </div>
        </div>

        <!-- 输入区 -->
        <div class="input-bar">
          <el-input
            v-model="draft"
            type="textarea"
            :rows="2"
            resize="none"
            maxlength="500"
            placeholder="描述您的症状，例如：头痛三天，伴有低烧……（仅作预问诊采集）"
            @keydown.enter.prevent.exact="send"
          />
          <div class="input-actions">
            <span class="hint">AI 只做症状采集与挂号引导，诊断与用药请以医生为准</span>
            <el-button type="primary" :loading="sending" :disabled="sending || !draft.trim()" @click="send">发送</el-button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 患者端「智能预问诊」页
 * 数据对接后端 AI 多智能体入口 /ai/patient-chat（AiAgentController）：
 *   POST /ai/patient-chat               发送消息，走 LangGraph 图流转，返回 {sessionId, reply, suggestDept, symptomSummary, currentStage, draftVersion, ...}
 *   GET  /ai/patient-chat/{id}/history  拉取会话历史
 *   GET  /ai/patient-chat/sessions      历史会话列表
 * 合规边界：AI 只做症状采集与挂号引导，不诊断、不开方；医生侧草稿仅作参考需人工审核。
 */
import { ref, reactive, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/stores/user'
import {
  fetchAiChatHistory,
  listAiChatSessions,
  streamAiChatMessage,
} from '@/api/aiagent'
import { fetchAppointmentDetail } from '@/api/appointment'

/** 用户 store（取 userId 用于持久化 sessionId 到 localStorage） */
const userStore = useUserStore()

/** 路由实例（卡片"查看详情/查看我的挂号"跳转用） */
const router = useRouter()

/**
 * 卡片按钮跳转（就诊详情/挂号列表）
 * @param {string} path 目标路由
 */
function go(path) {
  router.push(path)
}

/**
 * 就诊状态 → 卡片状态徽章样式类（候诊蓝 / 叫号橙 / 就诊中绿 / 已完成灰）
 * @param {string} status 状态码（WAITING/CALLING/IN_PROGRESS/FINISHED）
 * @returns {string} 样式类名
 */
function statusClass(status) {
  return {
    WAITING: 'st-waiting',
    CALLING: 'st-calling',
    IN_PROGRESS: 'st-progress',
    FINISHED: 'st-finished',
  }[status] || 'st-finished'
}

/**
 * 报告状态 → 报告卡徽章样式类（已上传橙 / 已解读蓝 / 已签名绿 / 其他灰）
 * @param {string} status 报告状态码（UPLOADED/ANALYZED/SIGNED）
 * @returns {string} 样式类名
 */
function reportStatusClass(status) {
  return {
    UPLOADED: 'st-uploaded',
    ANALYZED: 'st-analyzed',
    SIGNED: 'st-signed',
  }[status] || 'st-finished'
}

/**
 * 报告卡片是否有内容（报告或处方任一非空），用于空态提示
 * @param {object} card 报告卡片数据
 * @returns {boolean} true=有内容
 */
function hasReportItems(card) {
  return (card.reports && card.reports.length > 0) || (card.prescriptions && card.prescriptions.length > 0)
}

/** 消息框 DOM（滚动到底部用） */
const msgBoxRef = ref(null)

/** 会话状态：当前会话 ID、草稿、发送中 */
const currentSessionId = ref('')
const draft = ref('')
const sending = ref(false)

/** 历史会话列表 */
const sessions = ref([])
const sessionsLoading = ref(false)
/** 历史会话区域是否收起为最小化显示 */
const historyCollapsed = ref(false)

/** 当前会话消息列表 */
const messages = ref([])

/** 拉取历史会话列表（页面加载时） */
async function loadSessions() {
  sessionsLoading.value = true
  try {
    sessions.value = await listAiChatSessions()
  } catch {
    /* 拦截器已统一提示 */
  } finally {
    sessionsLoading.value = false
  }
}

/** 挂号单状态 → AI 卡片支付状态（PENDING_PAYMENT 待支付；PENDING/CONFIRMED 已支付；CANCELLED 已取消） */
function toCardPayStatus(apptStatus) {
  if (apptStatus === 'PENDING_PAYMENT') return 'UNPAID'
  if (apptStatus === 'CANCELLED') return 'CANCELLED'
  if (apptStatus === 'PENDING' || apptStatus === 'CONFIRMED' || apptStatus === 'FINISHED') return 'PAID'
  return 'UNPAID'
}

/**
 * 刷新历史消息中挂号卡片的支付状态（以挂号单实时数据为准）。
 * 解决"支付成功后再打开历史会话，卡片仍显示待支付/去支付"的问题。
 * @param {Array} list 消息数组
 */
async function refreshAppointmentCards(list) {
  if (!Array.isArray(list) || !list.length) return
  for (const m of list) {
    // 预问诊历史消息字段为 sender='AI'，实时消息字段为 side='ai'，两种都要兼容
    const isAi = m.side === 'ai' || m.sender === 'AI'
    if (!isAi || !m.card || m.card.type !== 'APPOINTMENT') continue
    const id = m.card.appointmentNo || m.card.appointmentId
    if (!id) continue
    try {
      const appt = await fetchAppointmentDetail(id)
      if (!appt) continue
      m.card.payStatus = toCardPayStatus(appt.status)
      m.card.status = appt.status
      if (appt.fee != null) m.card.fee = appt.fee
    } catch { /* 挂号单可能已不存在，保持原文案 */ }
  }
}

/** 打开指定会话：拉取历史、刷新挂号卡片状态并滚动到底部 */
async function openSession(sessionId) {
  flushAllTyping()   // 切走前先把上一条未打完的内容补全，避免旧定时器滚动新会话
  currentSessionId.value = sessionId
  messages.value = await fetchAiChatHistory(sessionId)
  await refreshAppointmentCards(messages.value)
  scrollToBottom()
}

/** 开始新会话：清空当前消息与会话 ID */
function startNewSession() {
  flushAllTyping()
  currentSessionId.value = ''
  messages.value = []
  draft.value = ''
  scrollToBottom()
}

/** 快捷提问 */
function quickAsk(text) {
  draft.value = text
  send()
}

/**
 * 打字机渲染器：把 SSE 收到的增量文本平滑地逐字显示。
 *
 * 背景：模型的 delta 粒度并不稳定，常常一次返回十几到几十个字符。
 * 直接拼接会出现"一段一段跳"的效果，因此这里做一层渲染队列：
 * AI 消息的增量先进队，再由定时器按字取出渲染。
 * 队列越长每帧取的字越多（自适应提速），避免大段回复拖太久。
 */
const typewriters = new Map()

/**
 * 把增量文本加入指定 AI 消息的渲染队列。
 * @param {object} msg AI 消息对象
 * @param {string} delta 增量文本
 */
function enqueueTyping(msg, delta) {
  if (!delta) return
  let state = typewriters.get(msg)
  if (!state) {
    state = { queue: '', timer: null, draining: false }
    typewriters.set(msg, state)
  }
  state.queue += delta
  if (msg.typing) msg.typing = false
  // 首次入队立即出字（避免 typing 占位消失后出现空白），后续交给定时器
  if (!state.draining) {
    state.draining = true
    pumpTyping(msg, state)
  }
}

/**
 * 消费渲染队列的一帧：严格每帧只输出 1 个字符（逐字效果）。
 * 队列越长帧间隔越短（提速靠频率而不是一次多吐字），
 * 既保证"一个字一个字"的观感，又避免长回复拖太久。
 * @param {object} msg AI 消息对象
 * @param {object} state 该消息对应的渲染状态
 */
function pumpTyping(msg, state) {
  if (!state.queue) {
    state.draining = false
    state.timer = null
    typewriters.delete(msg)
    return
  }
  msg.content += state.queue.slice(0, 1)
  state.queue = state.queue.slice(1)
  scrollToBottom()
  const len = state.queue.length
  const interval = len > 120 ? 14 : len > 60 ? 20 : len > 25 ? 26 : 32
  state.timer = setTimeout(() => pumpTyping(msg, state), interval)
}

/**
 * 立即补全某条消息剩余的待渲染文本（出错/卸载时避免文字卡在半途）。
 * @param {object} msg AI 消息对象
 */
function flushTyping(msg) {
  const state = typewriters.get(msg)
  if (!state) return
  if (state.timer) clearTimeout(state.timer)
  if (state.queue) msg.content += state.queue
  state.draining = false
  state.timer = null
  typewriters.delete(msg)
}

/** 清理所有未完成的渲染定时器（组件卸载时调用，防止泄漏） */
function flushAllTyping() {
  for (const [msg, state] of typewriters) {
    if (state.timer) clearTimeout(state.timer)
    if (state.queue) msg.content += state.queue
  }
  typewriters.clear()
}

function handleWindowFocus() {
  if (messages.value.length) refreshAppointmentCards(messages.value)
}
onBeforeUnmount(() => {
  flushAllTyping()
  window.removeEventListener('focus', handleWindowFocus)
})

/**
 * 发送消息（SSE 流式）：无会话时由服务端生成新 sessionId。
 * 发送后立即创建 AI 气泡，模型增量文本实时追加（无加载遮罩）；
 * done 事件回填会话 ID 与推荐科室标签。
 */
async function send() {
  const content = draft.value.trim()
  if (!content || sending.value) return
  sending.value = true
  draft.value = ''
  // 追加患者消息
  messages.value.push({
    sender: 'PATIENT',
    messageType: 'TEXT',
    content,
    createdAt: new Date().toISOString(),
  })
  // 创建空的 AI 气泡（流式逐字填充；typing 占位让首字前有即时反馈，无空白等待）
  // ★ 必须用 reactive 包裹：否则 push 进 messages 后，通过该局部变量修改 content
  //   不会触发 Vue 重渲染，表现为气泡卡在最初几个字，只有切换会话（数组被替换）才刷新
  const aiMsg = reactive({
    sender: 'AI',
    messageType: 'TEXT',
    content: '',
    deptTag: '',
    typing: true,
    createdAt: new Date().toISOString(),
  })
  messages.value.push(aiMsg)
  scrollToBottom()
  try {
    await streamAiChatMessage(
      { sessionId: currentSessionId.value || undefined, content },
      {
        // 模型增量文本：进渲染队列，逐字平滑输出到 AI 气泡
        onToken: (delta) => {
          enqueueTyping(aiMsg, delta)
        },
        // 流转完成：回填会话 ID 与建议科室标签；业务类节点（挂号/进度/报告）不产流式 token，
        // 回复在 done 事件 data.reply 中，需回填到气泡（无流式内容且队列已排空时才回填，避免覆盖/重复）
        onDone: (data) => {
          aiMsg.typing = false
          currentSessionId.value = data.sessionId || currentSessionId.value
          aiMsg.deptTag = data.suggestDept || ''
          // 结构化卡片（挂号成功/就诊进度），SSE done 事件回填实时渲染
          aiMsg.card = data.card || null
          if (!aiMsg.content && !typewriters.has(aiMsg) && data.reply) {
            // 业务类节点（挂号/进度/报告）没有流式 token，也走逐字渲染，保持一致的输出体验
            enqueueTyping(aiMsg, data.reply)
          }
          // ✅ 关键：把当前 sessionId 写 localStorage（用 ai_sid_ 前缀区分预问诊 vs 客服），供 ConsultCreate.vue 读取
          const uid = userStore.user?.id
          if (uid && data.sessionId) {
            localStorage.setItem(`ai_sid_${uid}`, data.sessionId)
          }
          if (sessions.value.length) loadSessions()
        },
        // 出错：立即补全已收到的内容，再在 AI 气泡中展示错误信息
        onError: (err) => {
          flushTyping(aiMsg)
          aiMsg.typing = false
          if (!aiMsg.content) {
            aiMsg.content = err.message
          } else {
            aiMsg.content += `\n（${err.message}）`
          }
        },
      }
    )
  } finally {
    sending.value = false
  }
}

/** 滚动消息框到底部 */
function scrollToBottom() {
  nextTick(() => {
    const box = msgBoxRef.value
    if (box) box.scrollTop = box.scrollHeight
  })
}

/** 时间格式化 */
function formatTime(t) {
  if (!t) return ''
  const d = new Date(t)
  const pad = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

onMounted(() => {
  loadSessions()
  window.addEventListener('focus', handleWindowFocus)
})
</script>

<style scoped>
.preconsult-page { padding: 24px; }

.page-head h2 { font-size: 22px; font-weight: 700; color: #1a1a2e; margin: 0 0 6px; }
.page-head p { font-size: 13px; color: #64748b; margin: 0 0 20px; }

.consult-grid {
  display: grid;
  grid-template-columns: 300px 1fr;
  gap: 20px;
  align-items: start;
}
/* 历史会话收起后只保留一张最小化标题卡，把更多宽度留给对话区 */
.consult-grid.history-collapsed { grid-template-columns: auto 1fr; }

.card {
  background: #fff;
  border-radius: 12px;
  border: 1px solid #eef0f4;
  box-shadow: 0 1px 3px rgba(16, 42, 67, 0.06);
}

.session-card { padding: 16px; max-height: 640px; display: flex; flex-direction: column; }
.session-card.is-collapsed { padding: 12px 14px; max-height: none; }
.session-card.is-collapsed .card-title { margin-bottom: 0; }
.card-title { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 12px; }
.card-title h3 { font-size: 15px; font-weight: 600; color: #1a1a2e; margin: 0; white-space: nowrap; }
.session-count { display: inline-block; margin-left: 4px; font-size: 12px; font-weight: 500; color: #94a3b8; }
.title-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
.collapse-btn { padding: 4px 8px; }
.session-list { flex: 1; min-height: 0; overflow-y: auto; padding-right: 2px; }
.session-list::-webkit-scrollbar { width: 6px; }
.session-list::-webkit-scrollbar-thumb { background: #cbd5e1; border-radius: 6px; }
.session-list::-webkit-scrollbar-track { background: transparent; }

.empty { color: #94a3b8; font-size: 13px; text-align: center; padding: 40px 0; }
.session-item {
  padding: 10px 12px; border-radius: 8px; cursor: pointer;
  border: 1px solid transparent; margin-bottom: 6px;
  transition: all 0.2s;
}
.session-item:hover { background: #f6f9ff; }
.session-item.active { background: #eaf2ff; border-color: #bfd9ff; }
.session-text {
  font-size: 13px; color: #334155; line-height: 1.5;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.session-time { font-size: 12px; color: #94a3b8; margin-top: 4px; }

.chat-card { display: flex; flex-direction: column; max-height: 640px; }
.msg-box { flex: 1; overflow: auto; padding: 20px; }
.chat-empty { text-align: center; color: #94a3b8; font-size: 14px; padding: 48px 0 16px; }
.robot-icon { font-size: 40px; margin-bottom: 12px; }
.chat-empty p { margin: 4px 0; }

.quick-chips { margin-top: 18px; display: flex; flex-wrap: wrap; gap: 10px; justify-content: center; }
.chip {
  border: 1px solid #c7dfff; background: #f2f8ff; color: #1E7AE6;
  font-size: 13px; padding: 6px 14px; border-radius: 100px; cursor: pointer;
  transition: all 0.2s;
}
.chip:hover { background: #1E7AE6; color: #fff; }

.msg { display: flex; gap: 10px; margin-bottom: 16px; }
.msg-ai .avatar {
  background: linear-gradient(135deg, #1E7AE6, #4D94EC); color: #fff; flex-shrink: 0;
}
.msg-me { flex-direction: row-reverse; }
.msg-me .avatar { background: #e2e8f0; color: #475569; flex-shrink: 0; }
.avatar {
  width: 34px; height: 34px; border-radius: 50%;
  display: flex; align-items: center; justify-content: center;
  font-size: 13px; font-weight: 600;
}
.bubble {
  max-width: 70%; padding: 10px 14px; border-radius: 10px; font-size: 14px; line-height: 1.7;
}
.msg-ai .bubble { background: #f2f7ff; color: #1e293b; }
.msg-me .bubble { background: #1E7AE6; color: #fff; }
.msg-content { word-break: break-word; }
.msg-content.typing { color: #999; font-style: italic; }
.msg-img img { max-width: 180px; max-height: 140px; border-radius: 8px; display: block; }
.dept-tag {
  display: inline-block; margin-top: 6px; font-size: 12px;
  background: #eef6ff; color: #1E7AE6; border: 1px solid #c7dfff;
  padding: 2px 10px; border-radius: 100px;
}
.msg-time { font-size: 11px; color: #94a3b8; margin-top: 6px; }

.input-bar { border-top: 1px solid #eef0f4; padding: 12px 16px; }
.input-actions { display: flex; align-items: center; justify-content: space-between; margin-top: 8px; }
.hint { font-size: 12px; color: #94a3b8; }

/* ===== 结构化卡片（挂号成功 / 就诊进度）===== */
.ai-card {
  margin-top: 10px; background: #fff; border: 1px solid #e6eefc;
  border-radius: 10px; overflow: hidden; min-width: 240px;
}
.ai-card-head {
  display: flex; align-items: center; gap: 6px;
  padding: 9px 12px; font-size: 13px; font-weight: 600; color: #166534;
  background: #f0fdf4; border-bottom: 1px solid #e6f4ea;
}
.ai-card-head.is-unpaid { color: #B7791F; background: #FFF7E6; border-bottom-color: #FDE8C8; }
.ai-card-head.is-unpaid .ai-card-dot { background: #F59E0B; }
.ai-card-head.is-cancelled { color: #8492A6; background: #F4F6F9; border-bottom-color: #E5EAF0; }
.ai-card-head.is-cancelled .ai-card-dot { background: #A7B1BF; }
.pay-fee { color: #E53935; font-weight: 700; }
.ai-card-dot { width: 7px; height: 7px; border-radius: 50%; background: #22c55e; }
.ai-card-body { padding: 10px 12px; }
.ai-row { display: flex; font-size: 13px; line-height: 1.9; color: #334155; }
.ai-k { width: 44px; flex-shrink: 0; color: #94a3b8; }
.ai-v { flex: 1; word-break: break-all; }
.ai-card-actions { padding: 0 12px 10px; text-align: right; }

/* 进度卡片：多条就诊记录 */
.visit-item { padding: 10px 12px; border-bottom: 1px solid #f1f5f9; }
.visit-item:last-child { border-bottom: none; }
.visit-top { display: flex; align-items: center; justify-content: space-between; margin-bottom: 2px; }
.visit-dept { font-size: 14px; font-weight: 600; color: #1e293b; }
.visit-status {
  font-size: 12px; padding: 1px 8px; border-radius: 100px; border: 1px solid transparent;
}
.st-waiting { background: #eff6ff; color: #1d4ed8; border-color: #bfdbfe; }
.st-calling { background: #fff7ed; color: #c2410c; border-color: #fed7aa; }
.st-progress { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.st-finished { background: #f1f5f9; color: #64748b; border-color: #e2e8f0; }

/* 报告卡片：缩略图 + 内容摘要 */
.report-body { display: flex; gap: 10px; align-items: flex-start; margin: 4px 0; }
.report-thumb { width: 52px; height: 68px; border-radius: 6px; flex-shrink: 0; border: 1px solid #e8f1fc; cursor: zoom-in; }
.report-thumb-ph { width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; background: #f1f5f9; color: #94a3b8; }
.report-thumb-ph svg { width: 22px; height: 22px; }
.report-info { flex: 1; min-width: 0; }
.st-uploaded { background: #fff7e6; color: #b45309; border-color: #fde68a; }
.st-analyzed { background: #eff6ff; color: #1d4ed8; border-color: #bfdbfe; }
.st-signed { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
.st-issued { background: #ecfdf5; color: #047857; border-color: #a7f3d0; }
</style>
