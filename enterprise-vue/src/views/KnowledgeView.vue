<template>
  <!--
    可运行 RAG 基线版本的知识库操作。解析、分块和词法检索在本地实现；
    真正的 Embedding 与向量数据库服务仍属于后续建设工作。
  -->
  <div>
    <PageHeader :title="t('knowledge.title')" :subtitle="t('knowledge.subtitle')">
      <template #actions>
        <!-- 隐藏的原生文件输入提供 multipart 文件；最终校验仍由服务端执行。 -->
        <input ref="fileInput" type="file" multiple hidden accept=".pdf,.docx,.xlsx,.txt,.md,.csv" @change="uploadFiles" />
        <el-button :icon="Upload" :disabled="!selectedDataset" :loading="uploading" @click="fileInput?.click()">{{ t('knowledge.upload') }}</el-button>
        <el-button type="primary" :icon="Plus" @click="datasetEditor = true">{{ t('knowledge.newDataset') }}</el-button>
      </template>
    </PageHeader>

    <div class="kb-layout">
      <!-- 所选知识库限定下方文档、分块、任务和检索请求的数据范围。 -->
      <aside>
        <div class="flex-between" style="margin-bottom:12px"><strong>{{ t('knowledge.knowledgeBases') }}</strong><el-tag size="small" effect="plain">{{ datasets.length }}</el-tag></div>
        <div v-loading="loading" class="dataset-list">
          <!-- 后端以字符串序列化大 ID，前端比较时也统一按字符串处理。 -->
          <div v-for="dataset in datasets" :key="dataset.dataset_id" class="dataset-card" :class="{ active: String(dataset.dataset_id) === String(selectedDataset?.dataset_id) }" @click="selectDataset(dataset)">
            <div class="flex-between"><span class="dataset-name">{{ dataset.name }}</span><StatusTag :value="dataset.status === 1 ? 'ACTIVE' : 'DISABLED'" /></div>
            <div class="dataset-desc">{{ dataset.description || t('knowledge.noDescription') }}</div>
            <div class="dataset-meta"><span>{{ t('knowledge.docs', { count: dataset.doc_count }) }}</span><span>{{ t('knowledge.chunks', { count: dataset.chunk_count }) }}</span><span>{{ t(`knowledge.visibilityOptions.${dataset.visibility}`, dataset.visibility) }}</span></div>
            <el-progress :percentage="datasetProgress(dataset)" :show-text="false" :stroke-width="4" class="mt-16" />
          </div>
          <div v-if="!datasets.length" class="empty-state">{{ t('knowledge.emptyDatasets') }}</div>
        </div>
      </aside>

      <section v-if="selectedDataset">
        <!-- 工作流操作展示后端支持的协作式暂停、恢复和取消状态。 -->
        <div v-if="activeTask" class="task-progress mb-18">
          <div class="flex-between">
            <div><strong>{{ t('knowledge.processing') }}</strong><div class="muted" style="font-size:11px;margin-top:4px">{{ t('knowledge.taskProgress', { id: activeTask.task_id, done: activeTask.done_items, total: activeTask.total_items }) }}</div></div>
            <StatusTag :value="activeTask.state" />
          </div>
          <el-progress :percentage="activeTask.progress" :status="activeTask.state === 'FAILED' ? 'exception' : activeTask.state === 'SUCCESS' ? 'success' : undefined" class="mt-16" />
          <div class="flex gap-8 mt-16">
            <el-button v-if="activeTask.state === 'RUNNING'" size="small" @click="taskAction('pause')">{{ t('common.pause') }}</el-button>
            <el-button v-if="activeTask.state === 'PAUSED'" size="small" type="primary" @click="taskAction('resume')">{{ t('common.resume') }}</el-button>
            <el-button v-if="['RUNNING','PAUSED'].includes(activeTask.state)" size="small" type="danger" plain @click="taskAction('cancel')">{{ t('common.cancel') }}</el-button>
          </div>
        </div>

        <el-card class="tabs-card">
          <div class="flex-between mb-18">
            <div><h2 style="margin:0">{{ selectedDataset.name }}</h2><p class="muted" style="margin:6px 0 0;font-size:12px">{{ selectedDataset.dataset_code }} · {{ selectedDataset.embedding_model }} · {{ t(`knowledge.chunkStrategies.${selectedDataset.chunk_strategy}`, selectedDataset.chunk_strategy) }}</p></div>
            <el-button text type="danger" @click="deleteDataset">{{ t('knowledge.deleteDataset') }}</el-button>
          </div>
          <el-tabs v-model="tab">
            <el-tab-pane :label="t('knowledge.documents')" name="documents">
              <div class="toolbar"><div class="muted" style="font-size:12px">{{ t('knowledge.parsedDocuments') }}</div><el-button :icon="Refresh" @click="loadDocuments">{{ t('common.refresh') }}</el-button></div>
              <el-table v-loading="documentsLoading" :data="documents" stripe>
                <el-table-column prop="file_name" :label="t('knowledge.document')" min-width="240" show-overflow-tooltip />
                <el-table-column prop="file_type" :label="t('knowledge.format')" width="90" />
                <el-table-column :label="t('knowledge.size')" width="100"><template #default="{ row }">{{ formatBytes(row.file_size) }}</template></el-table-column>
                <el-table-column :label="t('knowledge.parsing')" width="140"><template #default="{ row }"><StatusTag :value="row.parse_status" /></template></el-table-column>
                <el-table-column prop="chunk_count" :label="t('knowledge.chunksTab')" width="90" />
                <el-table-column prop="review_status" :label="t('knowledge.review')" width="120" />
                <el-table-column :label="t('common.actions')" width="120"><template #default="{ row }"><el-button link type="primary" @click="preview(row)">{{ t('common.details') }}</el-button></template></el-table-column>
              </el-table>
            </el-tab-pane>
            <!-- 向量 ID 仅为基线引用；当前未连接生产向量数据库。 -->
            <el-tab-pane :label="t('knowledge.chunksTab')" name="chunks">
              <div class="toolbar"><div class="muted" style="font-size:12px">{{ t('knowledge.upToChunks') }}</div><el-button :icon="Refresh" @click="loadChunks">{{ t('common.refresh') }}</el-button></div>
              <div v-loading="chunksLoading">
                <div v-for="chunk in chunks" :key="chunk.chunk_id" class="search-result">
                  <div class="search-result-head"><strong>{{ chunk.section || t('knowledge.documentChunk') }}</strong><span class="muted">{{ t('knowledge.page', { page: chunk.page_no || '—' }) }} · {{ t('knowledge.tokens', { count: chunk.token_count }) }}</span></div>
                  <p>{{ chunk.content }}</p><div class="muted mono" style="font-size:10px;margin-top:8px">{{ chunk.vector_id }}</div>
                </div>
                <div v-if="!chunks.length" class="empty-state">{{ t('knowledge.noChunks') }}</div>
              </div>
            </el-tab-pane>
            <!--
              检索演练使用词法评分，并可选择调用侧服务重排。
              此处召回率、精确率和延迟是演示常量，并非真实质量测量结果。
            -->
            <el-tab-pane :label="t('knowledge.playground')" name="search">
              <div class="toolbar">
                <el-input v-model="searchQuestion" :placeholder="t('knowledge.queryPlaceholder')" @keyup.enter="runSearch" />
                <el-input-number v-model="topK" :min="1" :max="10" />
                <el-switch v-model="rerank" :active-text="t('knowledge.rerank')" />
                <el-button type="primary" :loading="searching" @click="runSearch">{{ t('knowledge.search') }}</el-button>
              </div>
              <div v-if="retrieval">
                <div class="metric-strip">
                  <div class="metric-box"><span>{{ t('knowledge.recall') }}</span><strong>{{ percent(retrieval.metrics?.recall) }}</strong></div>
                  <div class="metric-box"><span>{{ t('knowledge.precision') }}</span><strong>{{ percent(retrieval.metrics?.precision) }}</strong></div>
                  <div class="metric-box"><span>{{ t('knowledge.latency') }}</span><strong>{{ retrieval.metrics?.latencyMs }} ms</strong></div>
                </div>
                <div v-for="(result, index) in retrieval.results" :key="index" class="search-result">
                  <div class="search-result-head"><strong>[{{ Number(index) + 1 }}] {{ result.document }}</strong><span class="muted">{{ t('knowledge.page', { page: result.page }) }}</span></div>
                  <p>{{ result.content }}</p>
                  <!-- 评分标签保持目标 API 结构，尽管当前底层仍是词法检索基线。 -->
                  <div class="score-bars"><span>{{ t('knowledge.vector') }} {{ result.vectorScore }}</span><span>BM25 {{ result.bm25Score }}</span><span>{{ t('knowledge.fused') }} {{ result.fusedScore }}</span><span>{{ t('knowledge.rerankScore') }} {{ result.rerankScore }}</span></div>
                </div>
              </div>
              <div v-else class="empty-state">{{ t('knowledge.runQuery') }}</div>
            </el-tab-pane>
          </el-tabs>
        </el-card>
      </section>
      <el-card v-else class="table-card"><div class="empty-state"><el-icon :size="38"><Collection /></el-icon><h3>{{ t('knowledge.selectDataset') }}</h3><p>{{ t('knowledge.selectDatasetCopy') }}</p></div></el-card>
    </div>

    <!-- 知识库配置描述目标检索行为；基线实现可能采用简化逻辑。 -->
    <el-dialog v-model="datasetEditor" :title="t('knowledge.newDatasetTitle')" width="620px">
      <el-form label-position="top" :model="datasetForm">
        <div class="form-grid">
          <el-form-item :label="t('knowledge.name')"><el-input v-model="datasetForm.name" /></el-form-item>
          <el-form-item :label="t('knowledge.code')"><el-input v-model="datasetForm.dataset_code" :placeholder="t('knowledge.uniqueCode')" /></el-form-item>
          <el-form-item :label="t('knowledge.embeddingModel')"><el-select v-model="datasetForm.embedding_model" style="width:100%"><el-option label="bge-m3" value="bge-m3" /><el-option label="text-embedding-3-large" value="text-embedding-3-large" /></el-select></el-form-item>
          <el-form-item :label="t('knowledge.visibility')"><el-select v-model="datasetForm.visibility" style="width:100%"><el-option v-for="(label, value) in visibilityOptions" :key="value" :label="label" :value="value" /></el-select></el-form-item>
          <el-form-item :label="t('knowledge.chunkStrategy')"><el-select v-model="datasetForm.chunk_strategy" style="width:100%"><el-option v-for="(label, value) in chunkStrategies" :key="value" :label="label" :value="value" /></el-select></el-form-item>
          <el-form-item :label="t('knowledge.chunkSize')"><el-input-number v-model="datasetForm.chunk_size" :min="100" :max="2000" /></el-form-item>
          <el-form-item :label="t('knowledge.overlap')"><el-input-number v-model="datasetForm.overlap" :min="0" :max="500" /></el-form-item>
          <el-form-item :label="t('knowledge.topK')"><el-input-number v-model="datasetForm.top_k" :min="1" :max="20" /></el-form-item>
          <el-form-item :label="t('knowledge.description')" class="span-2"><el-input v-model="datasetForm.description" type="textarea" :rows="3" /></el-form-item>
        </div>
      </el-form>
      <template #footer><el-button @click="datasetEditor=false">{{ t('common.cancel') }}</el-button><el-button type="primary" :loading="saving" @click="createDataset">{{ t('knowledge.createDataset') }}</el-button></template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 知识与 RAG 管理页面。
 *
 * 文档处理是异步流程：上传返回任务 ID，浏览器轮询工作流详情，
 * 任务进入终态后刷新有数量上限的文档和分块列表。签名预览 URL 按需申请，
 * 并由服务端控制过期时间。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { Collection, Plus, Refresh, Upload } from '@element-plus/icons-vue'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'

// 页面配置选项使用响应式翻译，切换语言时不需要重建表单。
const { t } = useI18n()
const visibilityOptions = computed(() => ({ TENANT: t('knowledge.visibilityOptions.TENANT'), ORG: t('knowledge.visibilityOptions.ORG'), PRIVATE: t('knowledge.visibilityOptions.PRIVATE') }))
const chunkStrategies = computed(() => ({ PARENT_CHILD: t('knowledge.chunkStrategies.PARENT_CHILD'), HEADING: t('knowledge.chunkStrategies.HEADING'), FIXED: t('knowledge.chunkStrategies.FIXED') }))

/** 将微服务 camelCase 响应键补为共享页面使用的 snake_case；已有 snake_case 值优先。 */
function normalizeRow(row: any) {
  if (!row || typeof row !== 'object' || Array.isArray(row)) return row
  const normalized: Record<string, any> = { ...row }
  Object.entries(row).forEach(([key, value]) => {
    const snake = key.replace(/([a-z0-9])([A-Z])/g, '$1_$2').toLowerCase()
    if (!(snake in normalized)) normalized[snake] = value
  })
  return normalized
}
/** 统一文档、知识库、分块和任务集合的字段命名，避免两套后端产生显示差异。 */
function normalizeRows(rows: any) { return Array.isArray(rows) ? rows.map(normalizeRow) : [] }

// 所选知识库是所有子资源和后台轮询任务的父级作用域。
const datasets = ref<any[]>([])
const selectedDataset = ref<any>(null)
const documents = ref<any[]>([])
const chunks = ref<any[]>([])
// 切换知识库时清空检索结果，避免展示上一个知识库的过期评分。
const retrieval = ref<any>(null)
const activeTask = ref<any>(null)
// 保留原生文件输入引用，使样式化按钮能打开选择器并重置文件。
const fileInput = ref<HTMLInputElement>()
// 独立加载标志避免表格、上传、检索和弹窗的加载状态相互覆盖。
const loading = ref(false)
const uploading = ref(false)
const documentsLoading = ref(false)
const chunksLoading = ref(false)
const searching = ref(false)
const saving = ref(false)
const datasetEditor = ref(false)
const tab = ref('documents')
// 检索问题默认留空，避免把中文演示文案写入英文界面的用户输入框。
const searchQuestion = ref('')
const topK = ref(5)
const rerank = ref(true)
// 同一时间只允许一个轮询循环；切换知识库或任务终态时清除旧循环。
let pollTimer: ReturnType<typeof setInterval> | null = null
// 默认值对齐目标配置，但不表示当前已经执行真实 Embedding。
const datasetForm = reactive<Record<string, any>>({ name:'', dataset_code:'', description:'', visibility:'TENANT', embedding_model:'bge-m3', chunk_strategy:'PARENT_CHILD', chunk_size:300, overlap:50, top_k:5, threshold:0.3, hybrid_weight:0.7, status:1 })
// 仅当前知识库文档参与可见完成率计算。
const readyDocuments = computed(() => documents.value.filter(doc => doc.parse_status === 'READY').length)
/** 计算所选知识库进度；未选中卡片保持为零。 */
function datasetProgress(dataset: any) {
  if (String(dataset.dataset_id) !== String(selectedDataset.value?.dataset_id)) return 0
  return dataset.doc_count ? Math.round(readyDocuments.value / dataset.doc_count * 100) : 0
}
/** 将字节数格式化为紧凑表格文本；小文件至少显示 1 KB。 */
function formatBytes(value: any) { const n = Number(value || 0); return n > 1024 * 1024 ? `${(n / 1024 / 1024).toFixed(1)} MB` : `${Math.max(1, Math.round(n / 1024))} KB` }
/** 将 API 返回的小数评分转换为整数百分比。 */
function percent(value: any) { return `${Math.round(Number(value || 0) * 100)}%` }
/** 重新加载数量有上限的知识库列表，并尽可能保留当前选择。 */
async function load() {
  loading.value = true
  try {
    const result = await api.get('/api/v1/resources/datasets', { page: 1, size: 200 })
    datasets.value = normalizeRows(result.records)
    if (selectedDataset.value) selectedDataset.value = datasets.value.find(item => String(item.dataset_id) === String(selectedDataset.value?.dataset_id)) || null
    if (!selectedDataset.value && datasets.value.length) await selectDataset(datasets.value[0])
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { loading.value = false }
}
/** 切换作用域，丢弃过期任务和结果，停止旧轮询后再加载子资源。 */
async function selectDataset(dataset: any) {
  selectedDataset.value = dataset
  retrieval.value = null
  activeTask.value = null
  if (pollTimer) clearInterval(pollTimer)
  await Promise.all([loadDocuments(), loadChunks()])
}
/**
 * 加载文档；若 API 报告解析任务尚未结束，则恢复轮询。
 * 真实工作流状态和租户归属始终由服务端裁决。
 */
async function loadDocuments() {
  if (!selectedDataset.value) return
  documentsLoading.value = true
  try {
    const result = await api.get(`/api/v1/kb/datasets/${selectedDataset.value.dataset_id}/documents`, { page: 1, size: 200 })
    documents.value = normalizeRows(result.records)
    // 工作流详情返回前，将中间解析状态映射为临时 RUNNING 任务用于展示。
    const running = documents.value.find(doc => doc.task_id && ['PENDING','PARSING','PARSED','INDEXING'].includes(doc.parse_status))
    if (running) { activeTask.value = { task_id: running.task_id, state:'RUNNING', progress:0, done_items:0, total_items:documents.value.length }; startPolling(running.task_id) }
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { documentsLoading.value = false }
}
/** 加载当前知识库数量有上限的分块预览。 */
async function loadChunks() {
  if (!selectedDataset.value) return
  chunksLoading.value = true
  try { chunks.value = normalizeRows(await api.get(`/api/v1/kb/datasets/${selectedDataset.value.dataset_id}/chunks`)) } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { chunksLoading.value = false }
}
/** 构造 multipart 请求，启动任务轮询，并确保最终重置文件选择器。 */
async function uploadFiles(event: Event) {
  const input = event.target as HTMLInputElement
  if (!input.files?.length || !selectedDataset.value) return
  const form = new FormData()
  Array.from(input.files).forEach(file => form.append('files', file))
  uploading.value = true
  try {
    const result = normalizeRow(await api.upload(`/api/v1/kb/datasets/${selectedDataset.value.dataset_id}/documents`, form))
    activeTask.value = { task_id: result.task_id, state:'RUNNING', progress:0, done_items:0, total_items:result.documents.length }
    startPolling(result.task_id)
    ElMessage.success(t('knowledge.queued', { count: result.documents.length }))
    await loadDocuments()
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { uploading.value = false; input.value = '' }
}
/**
 * 每 1.2 秒轮询一次工作流详情。短暂网络故障不会终止进度跟踪；
 * 任务进入终态后执行一次最终刷新。
 */
function startPolling(taskId: string | number) {
  if (pollTimer) clearInterval(pollTimer)
  pollTimer = setInterval(async () => {
    try {
      const task = normalizeRow(await api.get(`/api/v1/workflows/${taskId}`))
      activeTask.value = task
      // 先停止轮询再刷新，避免终态刷新周期重叠执行。
      if (['SUCCESS','PARTIAL_SUCCESS','FAILED','CANCELLED'].includes(task.state)) {
        if (pollTimer) clearInterval(pollTimer)
        pollTimer = null
        await Promise.all([loadDocuments(), loadChunks(), load()])
      }
    } catch { /* 短暂轮询异常留待下一轮重试 */ }
  }, 1200)
}
/** 发送协作式工作流命令；仅在恢复任务时重新启动轮询。 */
async function taskAction(action: string) {
  if (!activeTask.value) return
  try {
    activeTask.value = normalizeRow(await api.post(`/api/v1/workflows/${activeTask.value.task_id}/${action}`, {}))
    ElMessage.success(t(`workflow.${action}`))
    if (action === 'resume') startPolling(activeTask.value.task_id)
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 仅查询所选知识库，并可选择请求 Python 侧服务执行词法重排。 */
async function runSearch() {
  searching.value = true
  try {
    retrieval.value = await api.post('/api/v1/kb/search', { question: searchQuestion.value, datasetIds: [selectedDataset.value.dataset_id], topK: topK.value, rerank: rerank.value })
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { searching.value = false }
}
/** 创建知识库元数据；确定性集合名称保持目标 API 结构一致。 */
async function createDataset() {
  saving.value = true
  try {
    const dataset = normalizeRow(await api.post('/api/v1/resources/datasets', { ...datasetForm, vector_collection: `kb_${datasetForm.dataset_code.toLowerCase()}_v1`, version:1, doc_count:0, chunk_count:0 }))
    datasetEditor.value = false
    ElMessage.success(t('knowledge.datasetCreated'))
    await load()
    await selectDataset(dataset)
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { saving.value = false }
}
/** 确认删除知识库，并由后端清理受治理的子资源。 */
async function deleteDataset() {
  try {
    await ElMessageBox.confirm(t('knowledge.deleteConfirm'), t('common.confirmDelete'), { type: 'warning' })
    await api.del(`/api/v1/kb/datasets/${selectedDataset.value.dataset_id}`)
    selectedDataset.value = null
    activeTask.value = null
    await load()
  } catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/**
 * 申请短期签名 URL，避免暴露永久存储路径。
 * 浏览器打开预览标签页时，noopener 可阻止新页面访问 opener。
 */
async function preview(document: any) {
  try {
    const result = await api.get(`/api/v1/kb/files/${document.doc_id}/preview-url`)
    window.open(result.url, '_blank', 'noopener')
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
// 首次加载知识库后，自动选择首个可用知识库。
onMounted(load)
// 离开页面时清除定时器并停止后台轮询。
onBeforeUnmount(() => { if (pollTimer) clearInterval(pollTimer) })
</script>
