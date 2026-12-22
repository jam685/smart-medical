<script setup>
/**
 * 管理端「检查项目知识库」页面。
 *
 * 权威数据：sm_check_item；本页维护项目基础信息、别名、适用场景与启停状态，
 * 保存/启停后后端自动刷新检查项目检索索引；不物理删除项目，避免历史单据引用丢失。
 */
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import {
  fetchCheckItems,
  createCheckItem,
  updateCheckItem,
  updateCheckItemStatus,
  rebuildCheckItemIndex,
  fetchCheckItemIndexStatus,
} from '@/api/checkItems'

const items = ref([])
const loading = ref(false)
const keyword = ref('')
const statusFilter = ref('')
const indexStatus = ref(null)
const rebuilding = ref(false)

const dialogVisible = ref(false)
const saving = ref(false)
const editingId = ref(null)
const formRef = ref(null)
const form = ref(emptyForm())

const rules = {
  itemName: [{ required: true, message: '请输入项目名称', trigger: 'blur' }],
  category: [{ required: true, message: '请选择项目类别', trigger: 'change' }],
  execRoom: [{ required: true, message: '请输入执行科室', trigger: 'blur' }],
  scene: [{ required: true, message: '请输入适用场景', trigger: 'blur' }],
}

function emptyForm() {
  return {
    itemName: '',
    category: '检验',
    execRoom: '检验科',
    referencePrice: 0,
    aliases: '',
    scene: '',
  }
}

function formatTime(t) {
  return t ? String(t).replace('T', ' ').slice(0, 19) : '-'
}

async function load() {
  loading.value = true
  try {
    items.value = await fetchCheckItems({
      keyword: keyword.value.trim() || undefined,
      status: statusFilter.value || undefined,
    })
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    loading.value = false
  }
}

async function loadStatus() {
  try {
    indexStatus.value = await fetchCheckItemIndexStatus()
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  }
}

function resetSearch() {
  keyword.value = ''
  statusFilter.value = ''
  load()
}

function openCreate() {
  editingId.value = null
  form.value = emptyForm()
  dialogVisible.value = true
}

function openEdit(row) {
  editingId.value = row.id
  form.value = {
    itemName: row.itemName || '',
    category: row.category || '检验',
    execRoom: row.execRoom || '',
    referencePrice: row.referencePrice != null ? Number(row.referencePrice) : 0,
    aliases: row.aliases || '',
    scene: row.scene || '',
  }
  dialogVisible.value = true
}

async function submit() {
  if (!formRef.value) return
  try {
    await formRef.value.validate()
  } catch {
    return
  }
  const payload = {
    ...form.value,
    itemName: (form.value.itemName || '').trim(),
    execRoom: (form.value.execRoom || '').trim(),
    scene: (form.value.scene || '').trim(),
    aliases: (form.value.aliases || '').trim(),
  }
  saving.value = true
  try {
    if (editingId.value == null) {
      payload.status = 'ACTIVE'
      await createCheckItem(payload)
      ElMessage.success('检查项目已新增，检索索引已刷新')
    } else {
      const existing = items.value.find(x => x.id === editingId.value)
      payload.status = existing?.status || 'ACTIVE'
      await updateCheckItem(editingId.value, payload)
      ElMessage.success('检查项目已保存，检索索引已刷新')
    }
    dialogVisible.value = false
    await Promise.all([load(), loadStatus()])
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row) {
  const nextStatus = row.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  const action = nextStatus === 'ACTIVE' ? '启用' : '停用'
  try {
    await ElMessageBox.confirm(
      `确定${action}检查项目“${row.itemName}”吗？${nextStatus === 'DISABLED' ? '停用后将不再进入检索候选，也不能被开单；历史申请单保留。' : '启用后将重新进入目录与检索候选。'}`,
      `${action}检查项目`,
      { confirmButtonText: action, cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await updateCheckItemStatus(row.id, nextStatus)
    ElMessage.success(`已${action}“${row.itemName}”，检索索引已刷新`)
    await Promise.all([load(), loadStatus()])
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  }
}

async function rebuild() {
  rebuilding.value = true
  try {
    indexStatus.value = await rebuildCheckItemIndex()
    ElMessage.success('检查项目检索索引已重建')
  } catch (e) {
    // 错误提示由请求拦截器统一处理
  } finally {
    rebuilding.value = false
  }
}

onMounted(() => {
  load()
  loadStatus()
})
</script>

<template>
  <div class="check-item-page">
    <div class="page-head">
      <h2>检查项目知识库</h2>
      <p>维护院内检查项目、别名与适用场景，作为 AI 检查评估的候选来源；保存或启停后自动刷新检索索引，未变更项目复用向量缓存。</p>
    </div>

    <div class="card status-card">
      <div class="status-head">
        <div>
          <div class="status-title">检索索引状态</div>
          <div class="status-sub">
            当前 ACTIVE 项目 {{ indexStatus?.total ?? '-' }} 项，已向量化 {{ indexStatus?.vectorized ?? '-' }} 项，仅关键词可用 {{ indexStatus?.keywordOnly ?? '-' }} 项
          </div>
        </div>
        <el-button :icon="Refresh" :loading="rebuilding" @click="rebuild">重建索引</el-button>
      </div>
      <div class="status-meta">
        <span>向量模型：{{ indexStatus?.embeddingModel || '-' }}</span>
        <span>最近构建：{{ formatTime(indexStatus?.builtAt) }}</span>
      </div>
    </div>

    <div class="card">
      <div class="toolbar">
        <div class="filters">
          <el-input
            v-model="keyword"
            placeholder="搜索项目名称 / 别名 / 场景 / 科室"
            clearable
            style="width: 280px"
            @keyup.enter="load"
          />
          <el-select v-model="statusFilter" placeholder="状态" clearable style="width: 120px" @change="load">
            <el-option label="启用" value="ACTIVE" />
            <el-option label="停用" value="DISABLED" />
          </el-select>
          <el-button type="primary" @click="load">查询</el-button>
          <el-button @click="resetSearch">重置</el-button>
        </div>
        <el-button type="primary" :icon="Plus" @click="openCreate">新增检查项目</el-button>
      </div>

      <el-table :data="items" v-loading="loading" stripe row-key="id">
        <el-table-column prop="id" label="ID" width="66" />
        <el-table-column prop="itemName" label="项目名称" min-width="140" show-overflow-tooltip />
        <el-table-column prop="category" label="类别" width="84" />
        <el-table-column prop="execRoom" label="执行科室" width="100" show-overflow-tooltip />
        <el-table-column label="参考价" width="84">
          <template #default="{ row }">¥{{ Number(row.referencePrice || 0).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column prop="aliases" label="别名" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.aliases || '—' }}</template>
        </el-table-column>
        <el-table-column prop="scene" label="适用场景" min-width="200" show-overflow-tooltip />
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small">
              {{ row.status === 'ACTIVE' ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="132" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button
              link
              :type="row.status === 'ACTIVE' ? 'danger' : 'success'"
              size="small"
              @click="toggleStatus(row)"
            >
              {{ row.status === 'ACTIVE' ? '停用' : '启用' }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="table-tip">共 {{ items.length }} 项；停用项目不会进入检索候选，也不能被开单；历史申请单与报告保留原项目快照。</div>
    </div>

    <el-dialog
      v-model="dialogVisible"
      :title="editingId == null ? '新增检查项目' : '编辑检查项目'"
      width="620px"
      :close-on-click-modal="false"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="92px">
        <el-form-item label="项目名称" prop="itemName">
          <el-input v-model="form.itemName" maxlength="50" show-word-limit placeholder="如：幽门螺杆菌检测" />
        </el-form-item>
        <el-form-item label="项目类别" prop="category">
          <el-select v-model="form.category" style="width: 180px">
            <el-option label="检验" value="检验" />
            <el-option label="影像" value="影像" />
            <el-option label="功能检查" value="功能检查" />
          </el-select>
        </el-form-item>
        <el-form-item label="执行科室" prop="execRoom">
          <el-input v-model="form.execRoom" maxlength="50" placeholder="如：检验科" />
        </el-form-item>
        <el-form-item label="参考价格" prop="referencePrice">
          <el-input-number v-model="form.referencePrice" :min="0" :precision="2" :step="10" controls-position="right" />
          <span class="price-unit">元</span>
        </el-form-item>
        <el-form-item label="别名/同义词">
          <el-input
            v-model="form.aliases"
            type="textarea"
            :rows="2"
            maxlength="500"
            show-word-limit
            placeholder="英文逗号或中文逗号分隔，如：胃镜,电子胃镜,上消化道内镜"
          />
        </el-form-item>
        <el-form-item label="适用场景" prop="scene">
          <el-input
            v-model="form.scene"
            type="textarea"
            :rows="2"
            maxlength="500"
            show-word-limit
            placeholder="描述该检查适用的症状/场景，用于检索匹配，如：反复胃痛胃胀、反酸、消化性溃疡随访"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存并刷新索引</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.check-item-page { padding: 24px; }
.page-head h2 { font-size: 22px; font-weight: 700; color: #1a1a2e; margin: 0 0 6px; }
.page-head p { font-size: 13px; color: #64748b; margin: 0 0 20px; line-height: 1.6; }
.card {
  background: #fff;
  border-radius: 12px;
  border: 1px solid #eef0f4;
  box-shadow: 0 1px 3px rgba(16, 42, 67, 0.06);
  padding: 20px;
  margin-bottom: 16px;
}
.status-card { padding: 16px 20px; }
.status-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
.status-title { font-size: 14px; font-weight: 700; color: #1e293b; margin-bottom: 4px; }
.status-sub { font-size: 13px; color: #475569; line-height: 1.6; }
.status-meta { display: flex; flex-wrap: wrap; gap: 18px; margin-top: 10px; font-size: 12px; color: #94a3b8; }
.toolbar { display: flex; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 16px; flex-wrap: wrap; }
.filters { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.table-tip { margin-top: 12px; font-size: 12px; color: #94a3b8; line-height: 1.6; }
.price-unit { margin-left: 8px; font-size: 12px; color: #64748b; }
</style>
