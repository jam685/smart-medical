/**
 * 管理端「检查项目知识库」接口模块
 * 对应后端 CheckItemAdminController（前缀 /admin/check-items）
 *   GET    /admin/check-items                 列表/搜索
 *   POST   /admin/check-items                 新增
 *   PUT    /admin/check-items/{id}            编辑
 *   PATCH  /admin/check-items/{id}/status     启用/停用
 *   POST   /admin/check-items/rebuild         重建检索索引
 *   GET    /admin/check-items/index-status    索引状态
 * 说明：权威数据为 sm_check_item；每次变更后端自动刷新检查项目检索索引。
 */
import request from './request'

/** 检查项目列表（含停用项目）；keyword 可匹配名称/别名/场景/类别/科室，status 可过滤 ACTIVE/DISABLED */
export function fetchCheckItems(params = {}) {
  return request.get('/admin/check-items', { params })
}

/** 新增检查项目，保存后自动刷新索引 */
export function createCheckItem(payload) {
  return request.post('/admin/check-items', payload)
}

/** 编辑检查项目，保存后自动刷新索引 */
export function updateCheckItem(id, payload) {
  return request.put(`/admin/check-items/${id}`, payload)
}

/** 启用/停用检查项目；停用后不再进入检索和开单 */
export function updateCheckItemStatus(id, status) {
  return request.patch(`/admin/check-items/${id}/status`, { status })
}

/** 手动重建检查项目检索索引 */
export function rebuildCheckItemIndex() {
  return request.post('/admin/check-items/rebuild')
}

/** 当前检查项目检索索引状态 */
export function fetchCheckItemIndexStatus() {
  return request.get('/admin/check-items/index-status')
}
