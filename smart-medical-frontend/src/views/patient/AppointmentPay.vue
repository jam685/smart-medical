<script setup>
/**
 * 患者端「挂号缴费」页（一期模拟支付）。
 *
 * 流程：挂号提交 → 待支付（15 分钟）→ 确认支付 → 挂号成功（PENDING 待就诊）→ 去在线问诊。
 * 待支付状态可取消；支付成功后一期不支持在线取消/退款。
 */
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchAppointmentDetail, payAppointment, cancelAppointment } from '@/api/appointment'

const route = useRoute()
const router = useRouter()

const loading = ref(true)
const paying = ref(false)
const cancelling = ref(false)
const appt = ref(null)
/** 待支付剩余秒数 */
const remainingSeconds = ref(0)
let timer = null
let autoReloaded = false

const isPendingPayment = computed(() => appt.value?.status === 'PENDING_PAYMENT')
const isPaid = computed(() => ['PENDING', 'CONFIRMED'].includes(appt.value?.status))
const expired = computed(() => isPendingPayment.value && remainingSeconds.value <= 0)

const stateClass = computed(() => {
  if (isPendingPayment.value) return 'is-unpaid'
  if (isPaid.value) return 'is-paid'
  return 'is-cancelled'
})

const stateTitle = computed(() => {
  if (isPendingPayment.value) return expired.value ? '支付已超时' : '挂号待支付'
  if (isPaid.value) return '挂号成功'
  if (appt.value?.cancelReason === 'PAY_TIMEOUT') return '支付超时，号源已释放'
  return '挂号已取消'
})

const stateDesc = computed(() => {
  if (isPendingPayment.value) {
    return expired.value
      ? '超过 15 分钟未支付，号源已释放，请重新挂号。'
      : '请在 15 分钟内完成挂号费支付；支付成功后才算挂号成功。'
  }
  if (isPaid.value) {
    return '挂号费已支付，挂号单已确认。下一步可到「在线问诊」发起问诊，候诊期间在「就诊进度」查看叫号。'
  }
  return appt.value?.cancelReason === 'PAY_TIMEOUT'
    ? '您未在有效期内完成支付，号源已自动释放。'
    : '该挂号已取消，号源已释放。'
})

const stateIcon = computed(() => {
  if (isPendingPayment.value) return expired.value ? '!' : '¥'
  if (isPaid.value) return '✓'
  return '×'
})

const countdownText = computed(() => {
  const s = Math.max(0, remainingSeconds.value)
  const m = String(Math.floor(s / 60)).padStart(2, '0')
  const sec = String(s % 60).padStart(2, '0')
  return `${m}:${sec}`
})

function formatTime(str) {
  if (!str) return '--'
  const [date, time] = str.split(' ')
  return `${date} ${(time || '').slice(0, 5)}`
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

function startTimer() {
  stopTimer()
  autoReloaded = false
  if (!isPendingPayment.value || !appt.value?.payExpireAt) {
    remainingSeconds.value = 0
    return
  }
  const expireAt = new Date(String(appt.value.payExpireAt).replace(' ', 'T')).getTime()
  const calc = () => {
    remainingSeconds.value = Math.max(0, Math.ceil((expireAt - Date.now()) / 1000))
    if (remainingSeconds.value <= 0) {
      stopTimer()
      // 到点后向后端刷新一次：后端会清理超时支付单并释放号源
      if (!autoReloaded) {
        autoReloaded = true
        loadDetail()
      }
    }
  }
  calc()
  if (remainingSeconds.value > 0) {
    timer = setInterval(calc, 1000)
  }
}

async function loadDetail() {
  loading.value = true
  try {
    appt.value = await fetchAppointmentDetail(route.params.id)
    startTimer()
  } catch {
    appt.value = null
  } finally {
    loading.value = false
  }
}

async function handlePay() {
  if (paying.value || !isPendingPayment.value) return
  if (expired.value) {
    ElMessage.warning('支付已超时，号源已释放，请重新挂号')
    await loadDetail()
    return
  }
  paying.value = true
  try {
    const paid = await payAppointment(appt.value.id)
    appt.value = paid || appt.value
    stopTimer()
    remainingSeconds.value = 0
    ElMessage.success('支付成功，挂号已确认')
    // 再拉一次详情，确保支付状态/挂号状态与后端一致
    await loadDetail()
  } catch {
    // 请求拦截器已提示错误；刷新详情，超时/状态变化时同步最新状态
    await loadDetail()
  } finally {
    paying.value = false
  }
}

async function handleCancel() {
  try {
    await ElMessageBox.confirm(
      '取消后本次号源将释放，需要重新挂号。确定取消吗？',
      '取消挂号确认',
      { confirmButtonText: '确认取消', cancelButtonText: '再想想', type: 'warning', roundButton: true }
    )
  } catch {
    return
  }
  cancelling.value = true
  try {
    await cancelAppointment(appt.value.id)
    ElMessage.success('挂号已取消，号源已释放')
    await loadDetail()
  } finally {
    cancelling.value = false
  }
}

function goBack() {
  router.push('/patient/appointments')
}

function goDetail() {
  router.push(`/patient/appointments/${appt.value.id}`)
}

onMounted(loadDetail)
onUnmounted(stopTimer)
</script>

<template>
  <div class="pay-page" v-loading="loading">
    <div class="top-bar">
      <el-button text class="back-btn" @click="goBack">← 返回我的挂号</el-button>
      <h2 class="page-title brand-font">挂号缴费</h2>
      <span class="top-placeholder"></span>
    </div>

    <template v-if="appt">
      <div class="pay-card" :class="stateClass">
        <div class="pay-head">
          <div class="pay-icon">{{ stateIcon }}</div>
          <div class="pay-head-text">
            <h3>{{ stateTitle }}</h3>
            <p>{{ stateDesc }}</p>
          </div>
          <div class="pay-amount"><span>¥</span>{{ appt.fee ?? '--' }}</div>
        </div>

        <div class="info-list">
          <div class="info-row"><span class="i-label">就诊科室</span><span class="i-value">{{ appt.department }} · {{ appt.doctorName }} <span class="title-tag">{{ appt.doctorTitle }}</span></span></div>
          <div class="info-row"><span class="i-label">就诊时间</span><span class="i-value">{{ formatTime(appt.appointmentTime) }}</span></div>
          <div class="info-row"><span class="i-label">挂号单号</span><span class="i-value mono">{{ appt.orderNo }}</span></div>
          <div class="info-row" v-if="appt.queueNo"><span class="i-label">就诊序号</span><span class="i-value">第 {{ appt.queueNo }} 号</span></div>
          <div class="info-row"><span class="i-label">挂号费</span><span class="i-value fee">¥{{ appt.fee ?? '--' }}</span></div>
          <div class="info-row" v-if="isPaid"><span class="i-label">支付状态</span><span class="i-value paid">已支付</span></div>
        </div>

        <div v-if="isPendingPayment && !expired" class="countdown-box">
          请在 <strong>{{ countdownText }}</strong> 内完成支付，超时后号源将自动释放
        </div>
        <div v-if="isPendingPayment && !expired" class="mock-tip">
          演示环境：模拟支付，点击「确认支付」即支付成功，不会产生真实扣款。
        </div>

        <div class="pay-actions">
          <template v-if="isPendingPayment">
            <el-button type="primary" size="large" class="pay-btn" :loading="paying" :disabled="expired" @click="handlePay">
              确认支付 ¥{{ appt.fee ?? '--' }}
            </el-button>
            <el-button plain size="large" :loading="cancelling" @click="handleCancel">取消挂号</el-button>
          </template>
          <template v-else-if="isPaid">
            <el-button type="primary" size="large" @click="router.push('/patient/online-consults')">去在线问诊</el-button>
            <el-button plain size="large" @click="goDetail">查看挂号单</el-button>
          </template>
          <template v-else>
            <el-button type="primary" size="large" @click="router.push('/patient/appointments/create')">重新挂号</el-button>
            <el-button plain size="large" @click="goBack">返回我的挂号</el-button>
          </template>
        </div>
      </div>
    </template>

    <div v-else-if="!loading" class="empty-state">
      <p>该挂号不存在或已被删除</p>
      <el-button type="primary" @click="goBack">返回我的挂号</el-button>
    </div>
  </div>
</template>

<style scoped>
.pay-page { padding: 24px; max-width: 760px; margin: 0 auto; }
.top-bar { display: flex; align-items: center; justify-content: space-between; margin-bottom: 18px; }
.back-btn { color: #5A6B82; font-size: 14px; }
.page-title { font-size: 22px; margin: 0; color: #1A2B45; }
.top-placeholder { width: 120px; }
.pay-card { background: #fff; border-radius: 16px; border: 1px solid #eef0f4; box-shadow: 0 6px 24px rgba(16, 42, 67, 0.06); overflow: hidden; }
.pay-head { display: flex; align-items: center; gap: 16px; padding: 24px 28px; color: #fff; }
.pay-card.is-unpaid .pay-head { background: linear-gradient(135deg, #F59E0B, #FBBF24); }
.pay-card.is-paid .pay-head { background: linear-gradient(135deg, #10B981, #34D399); }
.pay-card.is-cancelled .pay-head { background: linear-gradient(135deg, #9CA3AF, #C4B5A0); }
.pay-icon { width: 48px; height: 48px; border-radius: 50%; background: rgba(255, 255, 255, 0.22); display: flex; align-items: center; justify-content: center; font-size: 24px; font-weight: 800; flex-shrink: 0; }
.pay-head-text { flex: 1; min-width: 0; }
.pay-head-text h3 { margin: 0 0 6px; font-size: 20px; }
.pay-head-text p { margin: 0; font-size: 13px; line-height: 1.6; opacity: 0.94; }
.pay-amount { font-size: 34px; font-weight: 800; white-space: nowrap; }
.pay-amount span { font-size: 18px; margin-right: 2px; }
.info-list { padding: 10px 28px; }
.info-row { display: flex; justify-content: space-between; gap: 16px; padding: 13px 0; border-bottom: 1px solid #f1f4f8; font-size: 14px; }
.info-row:last-child { border-bottom: none; }
.i-label { color: #8492A6; flex-shrink: 0; }
.i-value { color: #1A2B45; text-align: right; word-break: break-all; }
.i-value.mono { font-family: Consolas, Monaco, monospace; }
.i-value.fee { color: #E53935; font-weight: 800; font-size: 16px; }
.i-value.paid { color: #0E9F6E; font-weight: 700; }
.title-tag { display: inline-block; margin-left: 4px; padding: 1px 8px; border-radius: 100px; background: #EEF6FF; color: #1E7AE6; font-size: 12px; }
.countdown-box { margin: 6px 28px 0; padding: 12px 16px; border-radius: 10px; background: #FFF7E6; border: 1px solid #FDE8C8; color: #B7791F; font-size: 14px; text-align: center; }
.countdown-box strong { font-size: 18px; color: #D97706; }
.mock-tip { margin: 10px 28px 0; color: #94A3B8; font-size: 12.5px; text-align: center; }
.pay-actions { display: flex; justify-content: center; gap: 12px; padding: 22px 28px 28px; flex-wrap: wrap; }
.pay-btn { min-width: 220px; height: 46px; font-size: 16px; font-weight: 700; }
.empty-state { text-align: center; padding: 60px 20px; color: #94A3B8; }
</style>
