<template>
  <!--
    用户级长期记忆管理。基线召回接口使用词法评分，而非生产 Embedding 索引；
    后端归属校验仍是不可省略的安全要求。
  -->
  <div>
    <PageHeader :title="t('memory.title')" :subtitle="t('memory.subtitle')">
      <template #actions>
        <el-button :icon="Refresh" @click="load">{{ t('common.refresh') }}</el-button>
        <el-button v-if="canManage" type="primary" :icon="Plus" @click="openCreate">{{ t('memory.add') }}</el-button>
      </template>
    </PageHeader>

    <div class="stats-grid">
      <div class="stat-card"><div class="stat-label">{{ t('memory.active') }}</div><div class="stat-value">{{ summary.total || 0 }}</div><div class="stat-foot">{{ t('memory.signedInScope') }}</div></div>
      <div v-for="item in summary.byType || []" :key="item.memory_type" class="stat-card" style="--stat-color:#0ea5e9"><div class="stat-label">{{ t(`memory.types.${item.memory_type}`) }}</div><div class="stat-value">{{ item.count }}</div><div class="stat-foot">{{ t('memory.persisted') }}</div></div>
    </div>

    <div class="memory-layout">
      <el-card class="tabs-card memory-search-card">
        <!-- 界面文案描述目标能力；当前召回仍是按应用和用户隔离的词法检索。 -->
        <div class="flex-between"><div><h3 style="margin:0">{{ t('memory.recallTest') }}</h3><span class="muted" style="font-size:12px">{{ t('memory.recallCopy') }}</span></div><el-icon :size="24"><Search /></el-icon></div>
        <el-input v-model="searchQuery" type="textarea" :rows="3" class="mt-16" :placeholder="t('memory.queryPlaceholder')" @keyup.ctrl.enter="search" />
        <div class="flex-between mt-16"><el-select v-model="appFilter" clearable :placeholder="t('memory.allApplications')" style="width:200px"><el-option v-for="app in apps" :key="app.app_id" :label="app.app_name" :value="app.app_id" /></el-select><el-button type="primary" :loading="searching" @click="search">{{ t('memory.testRecall') }}</el-button></div>
        <div v-if="searchResults.length" class="mt-16">
          <div v-for="result in searchResults" :key="result.memory_id" class="memory-result">
            <div class="flex-between"><StatusTag :value="result.memory_type" :label="t(`memory.types.${result.memory_type}`)" /><span class="muted">{{ t('memory.score', { value: percent(result.score) }) }}</span></div>
            <p>{{ result.content }}</p>
          </div>
        </div>
      </el-card>

      <el-card class="tabs-card">
        <div class="toolbar">
          <div class="toolbar-left"><el-input v-model="keyword" class="search-input" :placeholder="t('memory.searchMemories')" :prefix-icon="Search" /><el-select v-model="typeFilter" clearable :placeholder="t('memory.allTypes')"><el-option v-for="type in types" :key="type" :label="t(`memory.types.${type}`)" :value="type" /></el-select></div>
          <div class="toolbar-right"><el-button v-if="canManage" type="danger" plain @click="clearMemories">{{ t('memory.clearScope') }}</el-button></div>
        </div>
        <!-- 服务端分页负责作用域和类型筛选；关键词只过滤当前已加载页。 -->
        <el-table v-loading="loading" :data="filteredMemories" stripe @row-dblclick="openEdit">
          <el-table-column prop="memory_type" :label="t('common.type')" width="130"><template #default="{ row }"><StatusTag :value="row.memory_type" :label="t(`memory.types.${row.memory_type}`)" /></template></el-table-column>
          <el-table-column prop="content" :label="t('memory.memory')" min-width="330" show-overflow-tooltip />
          <!-- 重要度以 0 到 1 的小数存储，并转换为百分比展示。 -->
          <el-table-column :label="t('memory.importance')" width="150"><template #default="{ row }"><el-progress :percentage="Math.round(row.importance * 100)" :stroke-width="6" :color="row.importance > 0.8 ? '#5b5bd6' : '#0ea5e9'" /></template></el-table-column>
          <el-table-column prop="hit_count" :label="t('memory.hits')" width="80" />
          <el-table-column prop="last_hit_time" :label="t('memory.lastRecalled')" width="170" />
          <el-table-column :label="t('common.actions')" width="90"><template #default="{ row }"><el-button v-if="canManage" link type="danger" @click="remove(row)">{{ t('common.delete') }}</el-button></template></el-table-column>
        </el-table>
        <div class="pager"><el-pagination v-model:current-page="page" v-model:page-size="pageSize" :total="total" layout="total, sizes, prev, pager, next" @current-change="loadMemories" @size-change="loadMemories" /></div>
      </el-card>
    </div>

    <!-- 过期时间仅在新建时填写；编辑时保留服务端已有的留存设置。 -->
    <el-dialog v-model="editorVisible" :title="editing ? t('memory.edit') : t('memory.add')" width="600px">
      <el-form label-position="top" :model="form">
        <el-form-item :label="t('apps.application')"><el-select v-model="form.appId" clearable style="width:100%"><el-option v-for="app in apps" :key="app.app_id" :label="app.app_name" :value="app.app_id" /></el-select></el-form-item>
        <el-form-item :label="t('common.type')"><el-select v-model="form.type" style="width:100%"><el-option v-for="type in types" :key="type" :label="t(`memory.types.${type}`)" :value="type" /></el-select></el-form-item>
        <el-form-item :label="t('memory.content')"><el-input v-model="form.content" type="textarea" :rows="5" /></el-form-item>
        <el-form-item :label="t('memory.importance')"><el-slider v-model="form.importance" :min="0" :max="1" :step="0.05" show-input /></el-form-item>
        <el-form-item v-if="!editing" :label="t('memory.expires')"><el-input-number v-model="form.expiresInDays" :min="1" :max="3650" :placeholder="t('memory.never')" /></el-form-item>
      </el-form>
      <template #footer><el-button @click="editorVisible=false">{{ t('common.cancel') }}</el-button><el-button type="primary" @click="save">{{ editing ? t('memory.update') : t('memory.save') }}</el-button></template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/** 记忆目录、词法召回演练和受权限控制的增删改查界面。 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import { api } from '../api/http'
import { useAuthStore } from '../stores/auth'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'

// 文案和错误提示随全局语言响应式更新，不修改已存储的记忆正文。
const { t } = useI18n()
// 缓存权限只控制按钮显隐；每次数据变更仍由 API 执行授权。
const auth = useAuthStore()
const apps = ref<any[]>([])
const memories = ref<any[]>([])
const summary = ref<any>({ total:0, byType:[] })
const searchResults = ref<any[]>([])
// 查询保持为空，由当前语言提供占位示例，避免把界面文案写入用户查询。
const searchQuery = ref('')
const appFilter = ref<any>()
const typeFilter = ref('')
const keyword = ref('')
// 支持的记忆分类与后端接口契约保持一致。
const types = ['PROFILE','FACT','PREFERENCE','SUMMARY']
const loading = ref(false)
const searching = ref(false)
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const editorVisible = ref(false)
const editing = ref(false)
const selectedMemoryId = ref<any>(null)
const form = reactive<Record<string, any>>({})
// 演示版本使用 memory:clear 作为新建、编辑、删除和清空的管理能力。
const canManage = computed(() => auth.hasPermission('memory:clear'))
// 搜索只处理当前页记录，不会查询其他用户或不可见数据。
const filteredMemories = computed(() => memories.value.filter(item => !keyword.value || String(item.content).toLowerCase().includes(keyword.value.toLowerCase())))
/** 将词法相似度评分转换为展示百分比。 */
function percent(value: any) { return `${Math.round(Number(value || 0) * 100)}%` }
/** 先加载应用选项和当前用户摘要，再请求首屏记忆列表。 */
async function load() {
  const [appResult, summaryResult] = await Promise.all([api.get('/api/v1/resources/apps', { page:1, size:200 }), api.get('/api/v1/memory/summary')])
  apps.value = appResult.records || []; summary.value = summaryResult
  await loadMemories()
}
/** 按所选应用和类型作用域获取服务端分页列表。 */
async function loadMemories() {
  loading.value = true
  try { const result = await api.get('/api/v1/memory', { appId:appFilter.value, type:typeFilter.value, page:page.value, size:pageSize.value }); memories.value = result.records || []; total.value = result.total || 0 }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { loading.value = false }
}
/** 询问后端对于测试问题会召回哪些作用域内记忆。 */
async function search() {
  searching.value = true
  try { searchResults.value = await api.get('/api/v1/memory/search', { query:searchQuery.value, appId:appFilter.value, topK:5 }) }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { searching.value = false }
}
/** 清除表单旧键，并为新记忆应用安全默认值。 */
function resetForm() { Object.keys(form).forEach(key => delete form[key]); Object.assign(form, { appId:appFilter.value, type:'FACT', content:'', importance:0.7, expiresInDays:undefined }) }
/** 打开新建表单；存在应用筛选时自动关联该应用。 */
function openCreate() { editing.value = false; selectedMemoryId.value = null; resetForm(); editorVisible.value = true }
/** 将已有记忆复制到编辑器，并将记录 ID 保留在表单之外。 */
function openEdit(row: any) {
  editing.value = true
  selectedMemoryId.value = row.memory_id
  Object.assign(form, { appId:row.app_id, type:row.memory_type, content:row.content, importance:row.importance })
  editorVisible.value = true
}
/** 创建或更新记忆后，从服务端刷新摘要和分页数据。 */
async function save() {
  try {
    if (editing.value) await api.put(`/api/v1/memory/${selectedMemoryId.value}`, { appId:form.appId, type:form.type, content:form.content, importance:form.importance })
    else await api.post('/api/v1/memory', { ...form })
    ElMessage.success(editing.value ? t('memory.updated') : t('memory.created'))
    editorVisible.value = false
    await load()
  }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 确认删除单条记忆；用户取消时不显示错误提示。 */
async function remove(row: any) {
  try { await ElMessageBox.confirm(t('memory.deleteConfirm'), t('common.confirmDelete'), { type:'warning' }); await api.del(`/api/v1/memory/${row.memory_id}`); await load() }
  catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/** 仅清空当前登录用户在所选应用范围内的启用记忆。 */
async function clearMemories() {
  try { await ElMessageBox.confirm(t('memory.clearConfirm'), t('memory.clearTitle'), { type:'warning' }); const result = await api.del('/api/v1/memory', { appId:appFilter.value } as any); ElMessage.success(t('memory.cleared', { count: result.cleared })); await load() }
  catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
// 页面挂载时加载应用、摘要和首屏记忆列表。
onMounted(load)
</script>
