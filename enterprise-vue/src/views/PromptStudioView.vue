<template>
  <!-- 提示词模板、不可变版本、可复用片段和 A/B 实验元数据。 -->
  <div>
    <PageHeader :title="t('prompts.title')" :subtitle="t('prompts.subtitle')">
      <template #actions><el-button type="primary" :icon="Plus" @click="openTemplate()">{{ t('prompts.newTemplate') }}</el-button></template>
    </PageHeader>

    <el-card class="tabs-card">
      <el-tabs v-model="tab">
        <!-- 草稿编译只用于预览；发布才会由服务端创建不可变版本快照。 -->
        <el-tab-pane :label="t('prompts.templatesVersions')" name="studio">
          <div class="prompt-layout">
            <div class="prompt-catalog">
              <div class="flex-between"><strong>{{ t('prompts.templates') }}</strong><el-tag size="small" effect="plain">{{ templates.length }}</el-tag></div>
              <div v-for="template in templates" :key="template.template_id" class="resource-item prompt-item" :class="{ active: String(template.template_id) === String(selected?.template_id) }" @click="selectTemplate(template)">
                <strong>{{ template.name }}</strong><span class="mono">{{ template.template_code }}</span>
              </div>
            </div>
            <div v-if="selected" class="prompt-workspace">
              <div class="toolbar">
                <div><h3 style="margin:0">{{ selected.name }}</h3><span class="muted" style="font-size:11px">{{ selected.description }}</span></div>
                <div class="flex gap-8">
                  <el-button :icon="Edit" @click="openTemplateEdit(selected)">{{ t('prompts.editTemplate') }}</el-button>
                  <el-button type="primary" :icon="Plus" @click="openVersion">{{ t('prompts.newVersion') }}</el-button>
                  <el-button text type="danger" @click="removeTemplate">{{ t('common.delete') }}</el-button>
                </div>
              </div>
              <el-form label-position="top">
                <el-form-item :label="t('prompts.promptContent')">
                  <!-- 编辑器内容只保留在本地，显式保存后才会创建新的草稿版本。 -->
                  <el-input v-model="editorContent" class="code-editor" type="textarea" :rows="12" />
                </el-form-item>
                <!-- 在本地识别占位符名称，使用户输入过程中即可看到对应变量输入框。 -->
                <div v-if="promptVariables.length" class="form-grid variable-grid">
                  <el-form-item v-for="name in promptVariables" :key="name" :label="name">
                    <el-input v-model="variables[name]" :placeholder="t('prompts.variableValue', { name })" />
                  </el-form-item>
                </div>
                <div class="flex-between">
                  <span class="muted" style="font-size:11px">{{ t('prompts.placeholderHint', { sample: promptPlaceholderSample, count: editorContent.length }) }}</span>
                  <el-button type="primary" :loading="compiling" @click="compile">{{ t('prompts.compileValidate') }}</el-button>
                </div>
              </el-form>
              <!-- 后端返回未解析变量，但不会持久化尚未保存的草稿内容。 -->
              <div v-if="compiled" class="compile-output mt-16">
                <div class="flex-between"><strong>{{ t('prompts.compiledOutput') }}</strong><StatusTag :value="compiled.ready ? 'READY' : 'WARNING'" /></div>
                <div class="output-panel mt-16">{{ compiled.content }}</div>
                <div class="flex gap-8 mt-16" style="flex-wrap:wrap">
                  <el-tag v-for="name in compiled.variables" :key="name" :type="compiled.missingVariables.includes(name) ? 'danger' : 'success'" effect="plain">{{ name }}</el-tag>
                </div>
              </div>

              <h3 class="section-title mt-24">{{ t('prompts.versionHistory') }}</h3>
              <el-table :data="filteredVersions" stripe>
                <el-table-column prop="version_no" :label="t('prompts.version')" width="100" />
                <el-table-column :label="t('prompts.state')" width="130"><template #default="{ row }"><StatusTag :value="row.state" /></template></el-table-column>
                <el-table-column prop="token_estimate" :label="t('prompts.estimatedTokens')" width="110" />
                <el-table-column prop="change_note" :label="t('prompts.changeNote')" min-width="220" show-overflow-tooltip />
                <el-table-column prop="published_time" :label="t('prompts.published')" width="170" />
                <el-table-column :label="t('common.actions')" width="210">
                  <template #default="{ row }">
                    <el-button link type="primary" @click="loadVersion(row)">{{ t('prompts.load') }}</el-button>
                    <el-button v-if="row.state !== 'PUBLISHED'" link type="success" @click="publishVersion(row)">{{ t('common.publish') }}</el-button>
                    <el-button link type="danger" @click="deleteVersion(row)">{{ t('common.delete') }}</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </div>
            <el-card v-else class="table-card"><div class="empty-state">{{ t('prompts.selectTemplate') }}</div></el-card>
          </div>
        </el-tab-pane>

        <!-- 片段是独立治理、可复用的提示词组件。 -->
        <el-tab-pane :label="t('prompts.fragments')" name="fragments">
          <div class="toolbar"><div><h3 style="margin:0">{{ t('prompts.reusableFragments') }}</h3><span class="muted" style="font-size:12px">{{ t('prompts.fragmentsCopy') }}</span></div><el-button type="primary" :icon="Plus" @click="openFragment">{{ t('prompts.newFragment') }}</el-button></div>
          <el-table :data="fragments" stripe>
            <el-table-column prop="name" :label="t('prompts.fragment')" min-width="180" />
            <el-table-column prop="fragment_code" :label="t('common.code')" width="180" />
            <el-table-column :label="t('common.type')" width="120"><template #default="{ row }">{{ t(`prompts.fragmentTypes.${row.fragment_type}`, row.fragment_type) }}</template></el-table-column>
            <el-table-column prop="content" :label="t('prompts.content')" min-width="300" show-overflow-tooltip />
            <el-table-column prop="usage_count" :label="t('prompts.uses')" width="90" />
            <el-table-column :label="t('common.actions')" width="210"><template #default="{ row }"><el-button link type="primary" @click="editFragment(row)">{{ t('common.edit') }}</el-button><el-button link type="primary" @click="openRender(row)">{{ t('prompts.render') }}</el-button><el-button link type="danger" @click="deleteFragment(row)">{{ t('common.delete') }}</el-button></template></el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- 流量比例和评分仅作为元数据；生产流量路由仍需接入 Agent 运行时。 -->
        <el-tab-pane :label="t('prompts.experiments')" name="experiments">
          <div class="toolbar"><div><h3 style="margin:0">{{ t('prompts.promptExperiments') }}</h3><span class="muted" style="font-size:12px">{{ t('prompts.experimentsCopy') }}</span></div><el-button type="primary" :icon="Plus" @click="openExperiment">{{ t('prompts.newExperiment') }}</el-button></div>
          <el-table :data="experiments" stripe>
            <el-table-column prop="name" :label="t('prompts.experiment')" min-width="190" />
            <el-table-column :label="t('prompts.metric')" width="130"><template #default="{ row }">{{ t(`prompts.metrics.${row.metric}`, row.metric) }}</template></el-table-column>
            <el-table-column :label="t('prompts.trafficSplit')" width="150"><template #default="{ row }">A {{ row.traffic_ratio }}% / B {{ 100 - row.traffic_ratio }}%</template></el-table-column>
            <el-table-column :label="t('prompts.scores')" width="160"><template #default="{ row }">A {{ number(row.variant_a_score) }} · B {{ number(row.variant_b_score) }}</template></el-table-column>
            <el-table-column :label="t('prompts.state')" width="120"><template #default="{ row }"><StatusTag :value="row.state" /></template></el-table-column>
            <el-table-column prop="winner" :label="t('prompts.winner')" width="100" />
            <el-table-column :label="t('common.actions')" width="180"><template #default="{ row }"><el-button link type="primary" @click="openExperiment(row)">{{ t('common.edit') }}</el-button><el-button v-if="row.state === 'RUNNING'" link type="success" @click="concludeExperiment(row)">{{ t('prompts.conclude') }}</el-button></template></el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- 模板变量以 JSON 文本编辑，并在提交前解析为数组。 -->
    <el-dialog v-model="templateDialog" :title="editingTemplate ? t('prompts.editTemplate') : t('prompts.newTemplate')" width="620px">
      <el-form label-position="top" :model="templateForm">
        <div class="form-grid">
          <el-form-item :label="t('common.name')"><el-input v-model="templateForm.name" /></el-form-item>
          <el-form-item :label="t('common.code')"><el-input v-model="templateForm.template_code" /></el-form-item>
          <el-form-item :label="t('prompts.category')"><el-select v-model="templateForm.category" style="width:100%"><el-option v-for="(label, value) in categories" :key="value" :label="label" :value="value" /></el-select></el-form-item>
          <el-form-item :label="t('common.description')" class="span-2"><el-input v-model="templateForm.description" /></el-form-item>
          <el-form-item :label="t('prompts.content')" class="span-2"><el-input v-model="templateForm.content" type="textarea" :rows="10" class="mono" /></el-form-item>
          <el-form-item :label="t('prompts.variablesJson')" class="span-2"><el-input v-model="templateForm.variables" type="textarea" :rows="3" class="mono" placeholder='["question","context"]' /></el-form-item>
        </div>
      </el-form>
      <template #footer><el-button @click="templateDialog=false">{{ t('common.cancel') }}</el-button><el-button type="primary" @click="saveTemplateDialog">{{ t('prompts.saveTemplate') }}</el-button></template>
    </el-dialog>

    <!-- 新版本初始状态为 DRAFT；只有发布接口才能改变其生命周期状态。 -->
    <el-dialog v-model="versionDialog" :title="t('prompts.newVersionTitle')" width="600px">
      <el-form label-position="top" :model="versionForm">
        <el-form-item :label="t('prompts.versionNumber')"><el-input v-model="versionForm.version_no" placeholder="v1.5" /></el-form-item>
        <el-form-item :label="t('prompts.content')"><el-input v-model="versionForm.content" type="textarea" :rows="12" class="mono" /></el-form-item>
        <el-form-item :label="t('prompts.changeNote')"><el-input v-model="versionForm.change_note" /></el-form-item>
      </el-form>
      <template #footer><el-button @click="versionDialog=false">{{ t('common.cancel') }}</el-button><el-button type="primary" @click="saveVersion">{{ t('prompts.createDraft') }}</el-button></template>
    </el-dialog>

    <el-dialog v-model="fragmentDialog" :title="editingFragment ? t('prompts.editFragment') : t('prompts.newFragment')" width="600px">
      <el-form label-position="top" :model="fragmentForm">
        <div class="form-grid"><el-form-item :label="t('common.name')"><el-input v-model="fragmentForm.name" /></el-form-item><el-form-item :label="t('common.code')"><el-input v-model="fragmentForm.fragment_code" /></el-form-item><el-form-item :label="t('common.type')"><el-select v-model="fragmentForm.fragment_type" style="width:100%"><el-option v-for="(label, value) in fragmentTypes" :key="value" :label="label" :value="value" /></el-select></el-form-item><el-form-item :label="t('prompts.content')" class="span-2"><el-input v-model="fragmentForm.content" type="textarea" :rows="7" /></el-form-item></div>
      </el-form>
      <template #footer><el-button @click="fragmentDialog=false">{{ t('common.cancel') }}</el-button><el-button type="primary" @click="saveFragment">{{ t('prompts.saveFragment') }}</el-button></template>
    </el-dialog>

    <!-- 实验版本选择器仅引用当前租户拥有的已发布或草稿版本 ID。 -->
    <el-dialog v-model="experimentDialog" :title="editingExperiment ? t('prompts.editExperiment') : t('prompts.newExperiment')" width="620px">
      <el-form label-position="top" :model="experimentForm"><div class="form-grid"><el-form-item :label="t('common.name')"><el-input v-model="experimentForm.name" /></el-form-item><el-form-item :label="t('evaluation.application')"><el-select v-model="experimentForm.app_id" style="width:100%"><el-option v-for="app in apps" :key="app.app_id" :label="app.app_name" :value="app.app_id" /></el-select></el-form-item><el-form-item :label="t('prompts.variantA')"><el-select v-model="experimentForm.variant_a" style="width:100%"><el-option v-for="version in versionCatalog" :key="version.version_id" :label="t('prompts.versionOption', { version: version.version_no, template: version.template_id })" :value="version.version_id" /></el-select></el-form-item><el-form-item :label="t('prompts.variantB')"><el-select v-model="experimentForm.variant_b" style="width:100%"><el-option v-for="version in versionCatalog" :key="version.version_id" :label="t('prompts.versionOption', { version: version.version_no, template: version.template_id })" :value="version.version_id" /></el-select></el-form-item><el-form-item :label="t('prompts.trafficA')"><el-input-number v-model="experimentForm.traffic_ratio" :min="1" :max="99" style="width:100%" /></el-form-item><el-form-item :label="t('prompts.metric')"><el-select v-model="experimentForm.metric" style="width:100%"><el-option v-for="(label, value) in metrics" :key="value" :label="label" :value="value" /></el-select></el-form-item></div></el-form>
      <template #footer><el-button @click="experimentDialog=false">{{ t('common.cancel') }}</el-button><el-button type="primary" @click="saveExperiment">{{ t('prompts.saveExperiment') }}</el-button></template>
    </el-dialog>

    <!-- 片段渲染解析 JSON 变量映射，并以文本方式安全展示服务端渲染结果。 -->
    <el-dialog v-model="renderDialog" :title="t('prompts.renderFragment')" width="640px">
      <el-form label-position="top"><el-form-item :label="t('prompts.variablesObject')"><el-input v-model="fragmentVariables" type="textarea" :rows="5" class="mono" placeholder='{"device":"BENCH-A03"}' /></el-form-item></el-form>
      <div v-if="rendered" class="output-panel">{{ rendered }}</div>
      <template #footer><el-button @click="renderDialog=false">{{ t('common.close') }}</el-button><el-button type="primary" @click="renderFragment">{{ t('prompts.render') }}</el-button></template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 提示词工程工作区。草稿编译和片段渲染由服务端执行；
 * 版本发布与实验结束则调用独立且受治理的生命周期接口。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { Edit, Plus } from '@element-plus/icons-vue'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'

// 表单枚举保持稳定值，仅显示标签随语言变化。
const { t } = useI18n()
const categories = computed(() => ({ ASSISTANT: t('prompts.categories.ASSISTANT'), DIAGNOSE: t('prompts.categories.DIAGNOSE'), EVAL: t('prompts.categories.EVAL') }))
const fragmentTypes = computed(() => ({ SAFETY: t('prompts.fragmentTypes.SAFETY'), QUALITY: t('prompts.fragmentTypes.QUALITY'), ROLE: t('prompts.fragmentTypes.ROLE'), FEW_SHOT: t('prompts.fragmentTypes.FEW_SHOT') }))
const metrics = computed(() => ({ satisfaction: t('prompts.metrics.satisfaction'), accuracy: t('prompts.metrics.accuracy'), safety: t('prompts.metrics.safety') }))

// 模板、版本、片段、实验和应用相互引用，因此一次性并发加载全部目录。
const templates = ref<any[]>([])
const apps = ref<any[]>([])
const versionCatalog = ref<any[]>([])
const fragments = ref<any[]>([])
const experiments = ref<any[]>([])
const selected = ref<any>(null)
// 编辑器和编译结果属于当前选中模板，切换模板时必须清空以避免串数据。
const editorContent = ref('')
const compiled = ref<any>(null)
const variables = ref<Record<string, string>>({})
// ID 统一按字符串比较，避免大整数版本号或模板 ID 丢失精度。
const filteredVersions = computed(() => versionCatalog.value.filter(version => String(version.template_id) === String(selected.value?.template_id)))
// 占位符示例仅用于界面提示，通过插值参数传入，避免语言包被 Vue I18n 当作嵌套消息编译。
const promptPlaceholderSample = '{{ variable }}'
// 按出现顺序识别 {{ name }} 占位符并去重，再生成变量输入表单。
const promptVariables = computed(() => {
  const names = new Set<string>()
  for (const match of editorContent.value.matchAll(/\{\{\s*([\w.-]+)\s*}}/g)) names.add(match[1])
  return [...names]
})
const compiling = ref(false)
const tab = ref('studio')
const templateDialog = ref(false)
const versionDialog = ref(false)
const fragmentDialog = ref(false)
const experimentDialog = ref(false)
const renderDialog = ref(false)
const editingTemplate = ref(false)
const editingFragment = ref(false)
const editingExperiment = ref(false)
const selectedFragment = ref<any>(null)
const selectedExperiment = ref<any>(null)
const rendered = ref('')
const fragmentVariables = ref('{}')
const templateForm = reactive<Record<string, any>>({})
const versionForm = reactive<Record<string, any>>({})
const fragmentForm = reactive<Record<string, any>>({})
const experimentForm = reactive<Record<string, any>>({})
// 通用新建和更新请求提交前，移除归属与审计等由服务端管理的保留字段。
const reservedFields = ['tenant_id', 'create_time', 'update_time', 'create_by', 'del_flag']
/** 复制表单记录，并移除主键及服务端管理字段，得到可提交载荷。 */
function writablePayload(source: Record<string, any>, idKey: string) {
  return Object.fromEntries(
    Object.entries({ ...source }).filter(([key]) => key !== idKey && !reservedFields.includes(key))
  )
}
/** 将可空的实验评分规范为保留两位小数的显示文本。 */
function number(value: any) { return Number(value || 0).toFixed(2) }
/** 并发获取相互独立的提示词目录，并尽可能保留当前选中模板。 */
async function load() {
  const [templateResult, versionResult, fragmentResult, experimentResult, appResult] = await Promise.all([
    api.get('/api/v1/resources/prompt-templates', { page:1, size:200 }),
    api.get('/api/v1/resources/prompt-versions', { page:1, size:500 }),
    api.get('/api/v1/resources/prompt-fragments', { page:1, size:200 }),
    api.get('/api/v1/resources/prompt-experiments', { page:1, size:200 }),
    api.get('/api/v1/resources/apps', { page:1, size:200 })
  ])
  templates.value = templateResult.records || []; versionCatalog.value = versionResult.records || []; fragments.value = fragmentResult.records || []; experiments.value = experimentResult.records || []; apps.value = appResult.records || []
  if (selected.value) selected.value = templates.value.find(template => String(template.template_id) === String(selected.value?.template_id)) || null
  if (!selected.value && templates.value.length) selectTemplate(templates.value[0])
}
/** 切换模板作用域，并丢弃上一模板的编辑变量和编译结果。 */
function selectTemplate(template: any) {
  selected.value = template
  editorContent.value = template.content
  compiled.value = null
  variables.value = {}
}
/** 打开空白模板表单，或复制不含不可变字段的已有记录。 */
function openTemplate(row?: any) {
  editingTemplate.value = Boolean(row)
  Object.keys(templateForm).forEach(key => delete templateForm[key])
  Object.assign(templateForm, row ? writablePayload(row, 'template_id') : { name:'', template_code:'', category:'ASSISTANT', description:'', content:'You are a railway training assistant.\n\nContext: {{context}}\nQuestion: {{question}}', variables:'["question","context"]', status:1 })
  if (typeof templateForm.variables !== 'string') templateForm.variables = JSON.stringify(templateForm.variables || [], null, 2)
  templateDialog.value = true
}
/** 确保编辑工作区和元数据表单始终指向同一个模板。 */
function openTemplateEdit(template: any) {
  selected.value = template
  editorContent.value = template.content
  openTemplate(template)
}
/** 解析变量 JSON，并通过通用资源 API 创建或更新模板。 */
async function saveTemplateDialog() {
  try {
    const payload = writablePayload(templateForm, 'template_id')
    if (typeof payload.variables === 'string') {
      // JSON 语法错误转换为本地化表单错误，避免直接暴露解析器英文原文。
      try { payload.variables = JSON.parse(payload.variables) } catch { throw new Error(t('common.invalidJson')) }
    }
    if (editingTemplate.value) await api.put(`/api/v1/resources/prompt-templates/${selected.value.template_id}`, payload)
    else await api.post('/api/v1/resources/prompt-templates', payload)
    templateDialog.value = false; await load(); ElMessage.success(t('prompts.templateSaved'))
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 确认删除模板，清空当前选择后重新加载可用模板。 */
async function removeTemplate() {
  try { await ElMessageBox.confirm(t('prompts.deleteTemplateConfirm'), t('common.confirmDelete'), { type:'warning' }); await api.del(`/api/v1/resources/prompt-templates/${selected.value.template_id}`); selected.value = null; await load() }
  catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/** 以当前编辑器内容初始化新草稿，并填入仅用于展示的粗略 Token 估算。 */
function openVersion() {
  Object.assign(versionForm, { version_no:'', content:editorContent.value, change_note:'', state:'DRAFT', token_estimate:Math.max(1, Math.floor(editorContent.value.length / 2)) })
  versionDialog.value = true
}
/** 持久化与当前选中模板绑定的草稿版本。 */
async function saveVersion() {
  try { await api.post('/api/v1/resources/prompt-versions', { ...versionForm, template_id:selected.value.template_id }); versionDialog.value = false; await load(); ElMessage.success(t('prompts.draftCreated')) }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 将历史版本内容载入编辑器，但不修改数据库中已存储版本。 */
function loadVersion(row: any) { editorContent.value = row.content; compiled.value = null; ElMessage.info(t('prompts.loadedVersion', { version: row.version_no })) }
/** 调用受治理的发布接口将草稿转为已发布版本，并刷新生命周期状态。 */
async function publishVersion(row: any) {
  try { await api.post(`/api/v1/prompts/versions/${row.version_id}/publish`, { changeNote:'Published from Prompt Studio' }); await load(); ElMessage.success(t('prompts.versionPublished')) }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 确认删除选中的提示词版本。 */
async function deleteVersion(row: any) {
  try { await ElMessageBox.confirm(t('prompts.deleteVersionConfirm', { version: row.version_no }), t('common.confirmDelete'), { type:'warning' }); await api.del(`/api/v1/resources/prompt-versions/${row.version_id}`); await load() }
  catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/** 使用已填变量编译未保存内容，使缺失占位符在预览阶段暴露。 */
async function compile() {
  compiling.value = true
  try { compiled.value = await api.post('/api/v1/prompts/compile', { templateId:selected.value.template_id, content:editorContent.value, variables:variables.value }) }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { compiling.value = false }
}
/** 新建或编辑可复用片段前重置片段表单状态。 */
function openFragment(row?: any) {
  editingFragment.value = Boolean(row)
  selectedFragment.value = row || null
  Object.keys(fragmentForm).forEach(key => delete fragmentForm[key])
  Object.assign(fragmentForm, row ? writablePayload(row, 'fragment_id') : { name:'', fragment_code:'', fragment_type:'SAFETY', content:'', usage_count:0, status:1 })
  fragmentDialog.value = true
}
/** 持久化片段元数据和内容，同时排除不可变的归属字段。 */
async function saveFragment() {
  try {
    const payload = writablePayload(fragmentForm, 'fragment_id')
    if (editingFragment.value) await api.put(`/api/v1/resources/prompt-fragments/${selectedFragment.value?.fragment_id}`, payload)
    else await api.post('/api/v1/resources/prompt-fragments', payload)
    fragmentDialog.value = false; await load(); ElMessage.success(t('prompts.fragmentSaved'))
  }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 选中已有片段并打开编辑表单。 */
async function editFragment(row: any) { selectedFragment.value = row; openFragment(row) }
/** 确认删除片段；若存在使用影响，由后端返回具体信息。 */
async function deleteFragment(row: any) {
  try { await ElMessageBox.confirm(t('prompts.deleteFragmentConfirm'), t('common.confirmDelete'), { type:'warning' }); await api.del(`/api/v1/resources/prompt-fragments/${row.fragment_id}`); await load() }
  catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/** 重置渲染输入和输出，避免上一个片段的渲染内容泄漏到当前片段。 */
function openRender(row: any) { selectedFragment.value = row; fragmentVariables.value = '{}'; rendered.value = ''; renderDialog.value = true }
/** 解析 JSON 变量映射，调用服务端渲染，并刷新片段使用次数。 */
async function renderFragment() {
  try {
    // JSON 变量必须是对象映射；语法错误使用稳定的本地化文案。
    let parsed: any
    try { parsed = JSON.parse(fragmentVariables.value) } catch { throw new Error(t('common.invalidJson')) }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error(t('common.invalidJson'))
    const result = await api.post(`/api/v1/prompts/fragments/${selectedFragment.value.fragment_id}/render`, { variables:parsed }); rendered.value = result.content; await load() }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 初始化默认各占 50% 流量的实验，或复制不含保留字段的已有实验。 */
function openExperiment(row?: any) {
  editingExperiment.value = Boolean(row)
  selectedExperiment.value = row || null
  Object.keys(experimentForm).forEach(key => delete experimentForm[key])
  Object.assign(experimentForm, row ? writablePayload(row, 'experiment_id') : { name:'', app_id:apps.value[0]?.app_id, variant_a:versionCatalog.value[0]?.version_id, variant_b:versionCatalog.value[1]?.version_id, traffic_ratio:50, metric:'satisfaction', state:'RUNNING', sample_count:0 })
  experimentDialog.value = true
}
/** 创建或更新实验配置；运行时流量分配不在本页面实现。 */
async function saveExperiment() {
  try {
    const payload = writablePayload(experimentForm, 'experiment_id')
    if (editingExperiment.value) await api.put(`/api/v1/resources/prompt-experiments/${selectedExperiment.value?.experiment_id}`, payload)
    else await api.post('/api/v1/resources/prompt-experiments', payload)
    experimentDialog.value = false; await load(); ElMessage.success(t('prompts.experimentSaved'))
  }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 请求服务端结束运行中的实验，并记录获胜版本。 */
async function concludeExperiment(row: any) {
  try { const result = await api.post(`/api/v1/prompts/experiments/${row.experiment_id}/conclude`, {}); ElMessage.success(t('prompts.experimentConcluded', { winner: result.winner })); await load() }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
// 工作区首次挂载时加载全部提示词相关目录。
onMounted(load)
</script>
