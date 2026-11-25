<template>
  <!-- 单租户范围内的 Agent 元数据、发布快照和回滚控制。 -->
  <div>
    <PageHeader :title="t('apps.title')" :subtitle="t('apps.subtitle')">
      <template #actions><el-button type="primary" :icon="Plus" @click="openEditor()">{{ t('apps.newApplication') }}</el-button></template>
    </PageHeader>

    <!-- 摘要卡片来自下方有数量上限的列表，不是全平台聚合统计。 -->
    <div class="stats-grid">
      <div class="stat-card"><div class="stat-label">{{ t('apps.totalApplications') }}</div><div class="stat-value">{{ apps.length }}</div><div class="stat-foot">{{ t('apps.acrossTenant') }}</div></div>
      <div class="stat-card" style="--stat-color:#16a34a"><div class="stat-label">{{ t('status.PUBLISHED') }}</div><div class="stat-value">{{ published }}</div><div class="stat-foot">{{ t('apps.availableToUsers') }}</div></div>
      <div class="stat-card" style="--stat-color:#d97706"><div class="stat-label">{{ t('status.DRAFT') }}</div><div class="stat-value">{{ apps.length - published }}</div><div class="stat-foot">{{ t('apps.awaitingPublication') }}</div></div>
      <div class="stat-card" style="--stat-color:#0ea5e9"><div class="stat-label">{{ t('apps.toolBindings') }}</div><div class="stat-value">{{ toolBindings }}</div><div class="stat-foot">{{ t('apps.enabledBindings') }}</div></div>
    </div>

    <el-card class="table-card">
      <div class="table-toolbar"><div class="toolbar"><div class="toolbar-left"><el-input v-model="keyword" class="search-input" :placeholder="t('apps.searchApplications')" :prefix-icon="Search" /></div><div class="toolbar-right"><el-button :icon="Refresh" @click="load">{{ t('common.refresh') }}</el-button></div></div></div>
      <!-- 搜索仅在已加载的应用页内执行。 -->
      <el-table :data="filteredApps" stripe>
        <el-table-column :label="t('apps.application')" min-width="240">
          <template #default="{ row }"><div class="flex gap-12" style="align-items:center"><el-avatar :size="38" :style="{ background: 'linear-gradient(135deg,#eeeeff,#c7d2fe)', color: '#4444b8' }"><el-icon><Grid /></el-icon></el-avatar><div><strong>{{ row.app_name }}</strong><div class="muted mono">{{ row.app_code }}</div></div></div></template>
        </el-table-column>
        <el-table-column :label="t('common.type')" width="130"><template #default="{ row }">{{ t(`apps.types.${row.app_type}`) }}</template></el-table-column>
        <el-table-column :label="t('common.model')" width="170"><template #default="{ row }">{{ modelName(row.model_config_id) }}</template></el-table-column>
        <el-table-column :label="t('apps.memory')" width="110"><template #default="{ row }">{{ t(`apps.memoryPolicies.${row.memory_policy}`) }}</template></el-table-column>
        <el-table-column :label="t('common.status')" width="110"><template #default="{ row }"><StatusTag :value="row.status === 1 ? 'PUBLISHED' : 'DRAFT'" /></template></el-table-column>
        <el-table-column prop="published_version" :label="t('apps.version')" width="90" />
        <el-table-column :label="t('common.actions')" width="280" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEditor(row)">{{ t('common.edit') }}</el-button>
            <el-button link type="primary" @click="openVersions(row)">{{ t('apps.versions') }}</el-button>
            <!-- 发布会由服务端创建不可变配置快照。 -->
            <el-button link type="success" @click="publish(row)">{{ t('common.publish') }}</el-button>
            <el-button link @click="router.push('/chat')">{{ t('apps.open') }}</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 编辑只修改草稿；发布是独立且受治理的操作。 -->
    <el-drawer v-model="editorVisible" :title="editing ? t('apps.editApplication') : t('apps.newApplication')" size="560px">
      <el-form label-position="top" :model="form">
        <div class="form-grid">
          <el-form-item :label="t('apps.applicationName')"><el-input v-model="form.app_name" /></el-form-item>
          <el-form-item :label="t('apps.applicationCode')"><el-input v-model="form.app_code" :placeholder="t('apps.uniqueCode')" /></el-form-item>
          <el-form-item :label="t('common.type')"><el-select v-model="form.app_type" style="width:100%"><el-option :label="t('apps.types.ASSISTANT')" value="ASSISTANT" /><el-option :label="t('apps.types.WORKFLOW')" value="WORKFLOW" /><el-option :label="t('apps.types.DIAGNOSE')" value="DIAGNOSE" /></el-select></el-form-item>
          <el-form-item :label="t('common.model')"><el-select v-model="form.model_config_id" style="width:100%"><el-option v-for="model in models" :key="model.model_id" :label="model.model_name" :value="model.model_id" /></el-select></el-form-item>
          <el-form-item :label="t('apps.memoryPolicy')"><el-select v-model="form.memory_policy" style="width:100%"><el-option :label="t('apps.memoryPolicies.NONE')" value="NONE" /><el-option :label="t('apps.memoryPolicies.SHORT')" value="SHORT" /><el-option :label="t('apps.memoryPolicies.LONG')" value="LONG" /></el-select></el-form-item>
          <el-form-item :label="t('apps.memoryWindow')"><el-input-number v-model="form.memory_window" :min="1" :max="30" style="width:100%" /></el-form-item>
          <el-form-item :label="t('fields.temperature')"><el-input-number v-model="form.temperature" :min="0" :max="2" :step="0.1" style="width:100%" /></el-form-item>
          <el-form-item :label="t('fields.max_tokens')"><el-input-number v-model="form.max_tokens" :min="256" :max="32000" style="width:100%" /></el-form-item>
          <!-- 基线实现仍以逗号分隔字符串兼容知识库 ID 字段。 -->
          <el-form-item :label="t('fields.kb_dataset_ids')" class="span-2"><el-input v-model="form.kb_dataset_ids" :placeholder="t('apps.commaSeparatedIds')" /></el-form-item>
          <el-form-item :label="t('fields.system_prompt')" class="span-2"><el-input v-model="form.system_prompt" type="textarea" :rows="7" /></el-form-item>
          <el-form-item :label="t('common.description')" class="span-2"><el-input v-model="form.description" type="textarea" :rows="3" /></el-form-item>
        </div>
      </el-form>
      <template #footer><el-button @click="editorVisible=false">{{ t('common.cancel') }}</el-button><el-button type="primary" :loading="saving" @click="save">{{ t('apps.saveApplication') }}</el-button></template>
    </el-drawer>

    <!-- 版本列表来自 publish() 创建的不可变快照。 -->
    <el-drawer v-model="versionsVisible" :title="`${selectedApp?.app_name || ''} · ${t('apps.versions')}`" size="620px">
      <el-table :data="versions" stripe>
        <el-table-column prop="version_no" :label="t('apps.version')" width="100" />
        <el-table-column prop="change_note" :label="t('fields.change_note')" min-width="220" />
        <el-table-column prop="operator_id" :label="t('fields.operator_id')" width="110" />
        <el-table-column prop="create_time" :label="t('common.created')" width="180" />
        <el-table-column label="" width="100"><template #default="{ row }"><el-button link type="primary" @click="rollback(row)">{{ t('apps.rollback') }}</el-button></template></el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
/**
 * Agent 应用管理。后端校验模型和知识库归属，创建发布快照，
 * 并使用可信的存储列名执行回滚。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Grid, Plus, Refresh, Search } from '@element-plus/icons-vue'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'

// 路由仅用于打开对话页；所有数据变更都通过 API 封装提交。
const router = useRouter()
// 翻译函数为响应式引用，切换语言后模板、计算属性和提示消息同步更新。
const { t } = useI18n()
// 应用、模型和工具绑定一并加载，用于名称解析和摘要卡片。
const apps = ref<any[]>([])
const models = ref<any[]>([])
const bindings = ref<any[]>([])
const versions = ref<any[]>([])
const keyword = ref('')
// 编辑抽屉与版本抽屉使用独立状态，避免互相打开时数据错乱。
const editorVisible = ref(false)
const versionsVisible = ref(false)
const editing = ref(false)
const saving = ref(false)
// selectedApp 为更新、发布和回滚操作提供 URL 所需的应用 ID。
const selectedApp = ref<any>(null)
const form = reactive<Record<string, any>>({})
// 状态 1 是 API 的启用或已发布约定；工具绑定统计排除已删除记录。
const published = computed(() => apps.value.filter(app => app.status === 1).length)
const toolBindings = computed(() => bindings.value.filter(item => item.enabled === 1 && item.del_flag === 0).length)
// 本地搜索忽略大小写，同时匹配显示名称和稳定应用编码。
const filteredApps = computed(() => apps.value.filter(app => `${app.app_name} ${app.app_code}`.toLowerCase().includes(keyword.value.toLowerCase())))
/** 模型 ID 按字符串解析，避免标签匹配时丢失精度。 */
function modelName(id: any) {
  return models.value.find(model => String(model.model_id) === String(id))?.model_name || t('apps.modelFallback', { id: id || '—' })
}

/** 各依赖目录请求互不依赖，因此并发加载以减少等待时间。 */
async function load() {
  const [appData, modelData, bindingData] = await Promise.all([
    api.get('/api/v1/resources/apps', { page: 1, size: 200 }),
    api.get('/api/v1/resources/models', { page: 1, size: 200 }),
    api.get('/api/v1/resources/app-tools', { page: 1, size: 500 })
  ])
  apps.value = appData.records || []
  models.value = modelData.records || []
  bindings.value = bindingData.records || []
}
/** 应用默认值前清空全部草稿键，防止不同记录间的数据残留。 */
function resetForm() {
  Object.keys(form).forEach(key => delete form[key])
  Object.assign(form, { app_name:'', app_code:'', app_type:'ASSISTANT', model_config_id:models.value[0]?.model_id, memory_policy:'SHORT', memory_window:10, temperature:0.3, max_tokens:2048, kb_dataset_ids:'', system_prompt:'You are a railway training assistant. Answer safely and cite sources.', description:'', icon:'Grid', status:0 })
}
/** 打开空白草稿，或复制已有应用的可编辑属性。 */
function openEditor(row?: any) {
  editing.value = Boolean(row)
  selectedApp.value = row || null
  resetForm()
  if (row) Object.keys(form).forEach(key => { if (row[key] !== undefined) form[key] = row[key] })
  editorVisible.value = true
}
/** 保存草稿后重新加载依赖摘要和模型名称。 */
async function save() {
  saving.value = true
  try {
    if (editing.value) await api.put(`/api/v1/resources/apps/${selectedApp.value.app_id}`, { ...form })
    else await api.post('/api/v1/resources/apps', { ...form })
    ElMessage.success(t('apps.applicationSaved'))
    editorVisible.value = false
    await load()
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { saving.value = false }
}
/** 收集变更说明，并请求服务端为当前草稿创建快照并发布。 */
async function publish(row: any) {
  try {
    const { value } = await ElMessageBox.prompt(t('apps.changeNotePrompt'), t('apps.publishApplication'), { inputPlaceholder: t('apps.releaseNote') })
    await api.post(`/api/v1/agent/apps/${row.app_id}/publish`, { changeNote: value || t('apps.publishedFromConsole') })
    ElMessage.success(t('apps.applicationPublished'))
    await load()
  } catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/** 加载数量有上限的版本目录，仅保留所选应用的快照。 */
async function openVersions(row: any) {
  selectedApp.value = row
  const result = await api.get('/api/v1/resources/app-versions', { page: 1, size: 200 })
  versions.value = (result.records || []).filter((item: any) => String(item.app_id) === String(row.app_id))
  versionsVisible.value = true
}
/** 确认回滚；服务端校验快照归属并恢复草稿。 */
async function rollback(version: any) {
  try {
    await ElMessageBox.confirm(t('apps.rollbackConfirm', { version: version.version_no }), t('apps.confirmRollback'), { type: 'warning' })
    await api.post(`/api/v1/agent/apps/${selectedApp.value.app_id}/rollback/${version.version_id}`, {})
    ElMessage.success(t('apps.applicationRolledBack'))
    await load()
  } catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
// 首次加载同时填充表格、模型选择器和工具绑定计数。
onMounted(load)
</script>
