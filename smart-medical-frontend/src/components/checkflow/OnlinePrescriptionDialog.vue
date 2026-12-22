<script setup>
/**
 * 在线问诊「开具处方」弹窗。
 * - 诊断只读，强制来自医生确认诊断（后端也会强制校验并使用确认诊断）；
 * - 医嘱和药品明细由医生填写；
 * - 提交 POST /prescriptions/consult/{consultId}，处方关联问诊与医生确认诊断。
 */
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Delete } from '@element-plus/icons-vue'
import { createConsultPrescription } from '@/api/prescription'

const props = defineProps({
  /** 弹窗可见性 */
  modelValue: { type: Boolean, default: false },
  /** 问诊记录 ID */
  consultId: { type: [Number, String], required: true },
  /** 医生确认诊断记录：{ id, diagnosis, advice, ... } */
  confirmedDiagnosis: { type: Object, default: null },
})
const emit = defineEmits(['update:modelValue', 'created'])

/** 医嘱 */
const advice = ref('')
/** 药品明细 */
const items = ref([])
/** 提交中 */
const submitting = ref(false)

function emptyItem() {
  return {
    drugName: '',
    specification: '',
    dosage: '',
    frequency: '',
    days: 3,
    quantity: '',
    usageMethod: '口服',
    remark: '',
  }
}

function resetForm() {
  advice.value = props.confirmedDiagnosis?.advice || ''
  items.value = [emptyItem()]
}

watch(() => props.modelValue, (visible) => {
  if (visible) resetForm()
})

function addItem() {
  items.value.push(emptyItem())
}
function removeItem(idx) {
  if (items.value.length <= 1) return
  items.value.splice(idx, 1)
}
function close() {
  if (submitting.value) return
  emit('update:modelValue', false)
}
function onVisibleChange(v) {
  emit('update:modelValue', v)
}

async function submit() {
  const validItems = items.value
    .filter(i => (i.drugName || '').trim())
    .map(i => ({
      drugName: i.drugName.trim(),
      specification: (i.specification || '').trim(),
      dosage: (i.dosage || '').trim(),
      frequency: (i.frequency || '').trim(),
      days: Number(i.days) || 1,
      quantity: (i.quantity || '').trim(),
      usageMethod: (i.usageMethod || '').trim(),
      remark: (i.remark || '').trim(),
    }))
  if (validItems.length === 0) {
    ElMessage.warning('至少添加一种药品')
    return
  }
  if (!props.confirmedDiagnosis?.diagnosis) {
    ElMessage.warning('尚无医生确认诊断，不能开具处方')
    return
  }
  submitting.value = true
  try {
    const res = await createConsultPrescription(props.consultId, {
      advice: advice.value.trim(),
      items: validItems,
    })
    ElMessage.success('处方已开具，已关联问诊与医生确认诊断')
    emit('created', res)
    emit('update:modelValue', false)
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="在线问诊开具处方"
    width="760px"
    :close-on-click-modal="false"
    @update:model-value="onVisibleChange"
  >
    <div class="opd-section">
      <div class="opd-label">诊断<span class="opd-hint">来自医生确认诊断，处方强制使用，不可修改</span></div>
      <el-input :model-value="confirmedDiagnosis?.diagnosis || ''" type="textarea" :rows="2" disabled />
      <div class="opd-note">如需修改诊断，请先在检查评估面板重新确认诊断。</div>
    </div>

    <div class="opd-section">
      <div class="opd-label">医嘱</div>
      <el-input
        v-model="advice"
        type="textarea"
        :rows="2"
        maxlength="1000"
        show-word-limit
        resize="vertical"
        placeholder="医嘱、用药注意事项等"
      />
    </div>

    <div class="opd-section">
      <div class="opd-drugs-head">
        <div class="opd-label">药品明细</div>
        <el-button type="primary" plain size="small" @click="addItem">
          <el-icon><Plus /></el-icon>&nbsp;添加药品
        </el-button>
      </div>
      <div v-for="(it, idx) in items" :key="idx" class="opd-drug-row">
        <div class="opd-drug-grid">
          <el-input v-model="it.drugName" placeholder="药品名称" />
          <el-input v-model="it.specification" placeholder="规格（如 0.5g*16片）" />
          <el-input v-model="it.dosage" placeholder="单次剂量（如 0.5g）" />
          <el-input v-model="it.frequency" placeholder="频次（如 每日3次）" />
          <el-input-number v-model="it.days" :min="1" :max="365" controls-position="right" />
          <el-input v-model="it.quantity" placeholder="数量（如 9片）" />
          <el-input v-model="it.usageMethod" placeholder="用法（如 口服）" />
          <el-input v-model="it.remark" placeholder="备注" />
        </div>
        <el-button text type="danger" :disabled="items.length <= 1" class="opd-del" @click="removeItem(idx)">
          <el-icon><Delete /></el-icon>
        </el-button>
      </div>
    </div>

    <template #footer>
      <el-button :disabled="submitting" @click="close">取消</el-button>
      <el-button type="primary" :loading="submitting" @click="submit">确认开具处方</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.opd-section { margin-bottom: 14px; }
.opd-label { font-size: 13px; font-weight: 600; color: #334155; margin-bottom: 6px; }
.opd-hint { font-weight: 400; color: #94a3b8; font-size: 11px; margin-left: 6px; }
.opd-note { color: #94a3b8; font-size: 11px; margin-top: 4px; }
.opd-drugs-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; }
.opd-drug-row { display: flex; gap: 6px; align-items: flex-start; margin-bottom: 6px; }
.opd-drug-grid { flex: 1; display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 6px; }
.opd-del { padding: 2px 4px; }
.opd-drug-grid :deep(.el-input-number) { width: 100%; }
</style>
