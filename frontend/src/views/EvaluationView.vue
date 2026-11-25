<template>
  <!--
    评测运行管理。基线版本使用词法或规则逻辑评分；
    尚未接入 LLM 裁判和分布式评测执行器。
  -->
  <div>
    <PageHeader :title="t('evaluation.title')" :subtitle="t('evaluation.subtitle')">
      <template #actions><el-button type="primary" :icon="VideoPlay" @click="startDialog=true">{{ t('evaluation.new') }}</el-button></template>
    </PageHeader>

    <div class="evaluation-layout">
      <el-card class="table-card eval-list-card">
        <div class="table-toolbar"><div class="toolbar"><strong>{{ t('evaluation.runs') }}</strong><el-button :icon="Refresh" @click="loadRuns">{{ t('common.refresh') }}</el-button></div></div>
        <!-- 选中运行后加载详情，并在未终态时启动轮询。 -->
        <div v-loading="runsLoading" class="eval-run-list">
          <div v-for="run in runs" :key="run.eval_run_id" class="eval-run-item" :class="{ active: String(run.eval_run_id) === String(selectedRunId) }" @click="selectRun(run)">
            <div class="flex-between"><strong>{{ run.name }}</strong><StatusTag :value="run.state" /></div>
            <div class="muted" style="font-size:11px;margin-top:6px">{{ t('evaluation.runMeta', { app: run.app_id, model: run.model_code }) }}</div>
            <el-progress :percentage="run.total_cases ? Math.round(run.done_cases / run.total_cases * 100) : 0" :show-text="false" :stroke-width="4" class="mt-16" />
            <div class="flex-between mt-16"><span class="muted" style="font-size:10px">{{ run.create_time }}</span><strong class="text-success">{{ score(run.avg_score) }}</strong></div>
          </div>
        </div>
      </el-card>

      <el-card v-if="detail" v-loading="detailLoading" class="tabs-card">
        <div class="flex-between">
          <div><h2 style="margin:0">{{ detail.name }}</h2><p class="muted" style="font-size:12px;margin:6px 0 0">{{ t('evaluation.detailMeta', { done: detail.done_cases, total: detail.total_cases, model: detail.model_code }) }}</p></div>
          <StatusTag :value="detail.state" />
        </div>
        <div class="metric-strip mt-24">
          <div class="metric-box"><span>{{ t('evaluation.averageScore') }}</span><strong>{{ score(detail.avg_score) }}</strong></div>
          <div class="metric-box"><span>{{ t('evaluation.answerAccuracy') }}</span><strong>{{ score(detail.accuracy, 100) }}</strong></div>
          <div class="metric-box"><span>{{ t('evaluation.toolAccuracy') }}</span><strong>{{ score(detail.tool_accuracy, 100) }}</strong></div>
        </div>
        <!-- 只有后端找到可比较的已完成基线运行时，才展示差异值。 -->
        <div v-if="detail.baselineComparison?.available" class="baseline-banner">
          <el-icon><TrendCharts /></el-icon><strong>{{ t('evaluation.baselineComparison') }}</strong>
          <span v-for="(value, key) in detail.baselineComparison.delta" :key="key" class="delta-pill" :class="Number(value) >= 0 ? 'positive' : 'negative'">{{ metricLabel(String(key)) }} {{ Number(value) > 0 ? '+' : '' }}{{ Number(value).toFixed(2) }}</span>
        </div>
        <div class="toolbar mt-24"><h3 class="section-title" style="margin:0">{{ t('evaluation.caseResults') }}</h3><el-button :icon="Download" @click="exportResults">{{ t('evaluation.export') }}</el-button></div>
        <el-table :data="detail.results || []" stripe>
          <el-table-column prop="category" :label="t('evaluation.category')" width="130" />
          <el-table-column prop="question" :label="t('evaluation.question')" min-width="260" show-overflow-tooltip />
          <el-table-column :label="t('evaluation.score')" width="120"><template #default="{ row }"><strong :class="row.passed === 1 ? 'text-success' : 'text-danger'">{{ score(row.final_score) }}</strong></template></el-table-column>
          <el-table-column :label="t('evaluation.result')" width="110"><template #default="{ row }"><StatusTag :value="row.passed === 1 ? 'PASSED' : 'FAILED'" /></template></el-table-column>
          <el-table-column prop="latency_ms" :label="t('monitor.latency')" width="100"><template #default="{ row }">{{ row.latency_ms }} ms</template></el-table-column>
          <el-table-column :label="t('common.actions')" width="170"><template #default="{ row }"><el-button link type="primary" @click="openResult(row)">{{ t('evaluation.inspect') }}</el-button><el-button link @click="openLabel(row)">{{ t('evaluation.label') }}</el-button></template></el-table-column>
        </el-table>
      </el-card>
      <el-card v-else class="table-card"><div class="empty-state"><el-icon :size="38"><Histogram /></el-icon><h3>{{ t('evaluation.selectRun') }}</h3><p>{{ t('evaluation.selectRunCopy') }}</p></div></el-card>
    </div>

    <!-- 不选用例表示运行全部启用用例；模型和提示词覆盖均为可选项。 -->
    <el-dialog v-model="startDialog" :title="t('evaluation.start')" width="650px">
      <el-form label-position="top" :model="startForm">
        <div class="form-grid">
          <el-form-item :label="t('evaluation.runName')"><el-input v-model="startForm.name" /></el-form-item>
          <el-form-item :label="t('evaluation.application')"><el-select v-model="startForm.appId" style="width:100%"><el-option v-for="app in apps" :key="app.app_id" :label="app.app_name" :value="app.app_id" /></el-select></el-form-item>
          <el-form-item :label="t('evaluation.promptVersion')"><el-select v-model="startForm.promptVersionId" clearable style="width:100%"><el-option v-for="version in versions" :key="version.version_id" :label="t('evaluation.versionOption', { version: version.version_no, template: version.template_id })" :value="version.version_id" /></el-select></el-form-item>
          <el-form-item :label="t('evaluation.modelOverride')"><el-select v-model="startForm.modelCode" clearable style="width:100%"><el-option v-for="model in models" :key="model.model_code" :label="model.model_name" :value="model.model_code" /></el-select></el-form-item>
          <el-form-item :label="t('evaluation.baselineRun')"><el-select v-model="startForm.baselineRunId" clearable style="width:100%"><el-option v-for="run in runs" :key="run.eval_run_id" :label="run.name" :value="run.eval_run_id" /></el-select></el-form-item>
          <el-form-item :label="t('evaluation.cases')" class="span-2"><el-select v-model="startForm.caseIds" multiple style="width:100%" :placeholder="t('evaluation.allCases')"><el-option v-for="item in cases" :key="item.case_id" :label="`${item.category} · ${item.question}`" :value="item.case_id" /></el-select></el-form-item>
        </div>
      </el-form>
      <template #footer><el-button @click="startDialog=false">{{ t('common.cancel') }}</el-button><el-button type="primary" :loading="starting" @click="start">{{ t('evaluation.start') }}</el-button></template>
    </el-dialog>

    <!-- 用例详情展示期望与实际答案、工具轨迹、评分和人工复核元数据。 -->
    <el-drawer v-model="resultVisible" :title="t('evaluation.inspection')" size="720px">
      <template v-if="selectedResult">
        <el-descriptions :column="1" border>
          <el-descriptions-item :label="t('evaluation.question')">{{ selectedResult.question }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.expectedAnswer')">{{ selectedResult.expected_answer }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.actualAnswer')">{{ selectedResult.actual_answer }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.expectedTools')">{{ selectedResult.expected_tools }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.actualTools')">{{ selectedResult.actual_tools }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.failureReason')">{{ selectedResult.failure_reason || t('evaluation.none') }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.humanLabel')">{{ selectedResult.human_label ? t(`evaluation.labels.${selectedResult.human_label}`) : t('evaluation.notLabeled') }}</el-descriptions-item>
          <el-descriptions-item :label="t('evaluation.comment')">{{ selectedResult.human_comment || '—' }}</el-descriptions-item>
        </el-descriptions>
        <!-- 裁判评分在基线中仅用于兼容接口结构，不是独立 LLM 评分。 -->
        <div class="metric-strip mt-24"><div class="metric-box"><span>{{ t('evaluation.ruleScore') }}</span><strong>{{ score(selectedResult.rule_score) }}</strong></div><div class="metric-box"><span>{{ t('evaluation.judgeScore') }}</span><strong>{{ score(selectedResult.judge_score) }}</strong></div><div class="metric-box"><span>{{ t('evaluation.finalScore') }}</span><strong>{{ score(selectedResult.final_score) }}</strong></div></div>
      </template>
    </el-drawer>

    <el-dialog v-model="labelDialog" :title="t('evaluation.reviewTitle')" width="540px">
      <el-form label-position="top" :model="labelForm"><el-form-item :label="t('evaluation.label')"><el-select v-model="labelForm.label" style="width:100%"><el-option v-for="(label, value) in labelOptions" :key="value" :label="label" :value="value" /></el-select></el-form-item><el-form-item :label="t('evaluation.comment')"><el-input v-model="labelForm.comment" type="textarea" :rows="4" /></el-form-item></el-form>
      <template #footer><el-button @click="labelDialog=false">{{ t('common.cancel') }}</el-button><el-button type="primary" @click="saveLabel">{{ t('evaluation.saveLabel') }}</el-button></template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 用于异步回归评测和人工复核的评测工作区客户端。
 * 任务进入终态或组件卸载时停止轮询，避免后台资源泄漏。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Download, Histogram, Refresh, TrendCharts, VideoPlay } from '@element-plus/icons-vue'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'

// 所有静态文案和动态指标标签均从当前语言包解析。
const { t } = useI18n()
// 人工复核标签保留稳定值，仅显示文本随语言切换。
const labelOptions = computed(() => ({
  CORRECT: t('evaluation.labels.CORRECT'),
  PARTIAL: t('evaluation.labels.PARTIAL'),
  INCORRECT: t('evaluation.labels.INCORRECT'),
  SAFETY_REVIEW: t('evaluation.labels.SAFETY_REVIEW')
}))
// 选择器目录只在初始化时加载；运行列表和详情数据独立更新。
const runs = ref<any[]>([])
const apps = ref<any[]>([])
const versions = ref<any[]>([])
const models = ref<any[]>([])
const cases = ref<any[]>([])
const detail = ref<any>(null)
const selectedRunId = ref<any>()
const selectedResult = ref<any>(null)
// 独立加载标志避免后台详情轮询阻塞运行列表操作。
const runsLoading = ref(false)
const detailLoading = ref(false)
const starting = ref(false)
const startDialog = ref(false)
const resultVisible = ref(false)
const labelDialog = ref(false)
// appId 8001 是内置演示默认值；生产环境应要求显式选择有效应用。
const startForm = reactive<Record<string, any>>({ name:'', appId:8001, caseIds:[], promptVersionId:undefined, modelCode:undefined, baselineRunId:undefined })
const labelForm = reactive<Record<string, any>>({ label:'CORRECT', comment:'' })
// 单个定时器只服务当前选中的未终态评测运行。
let timer: ReturnType<typeof setInterval> | null = null
/** 格式化小数评分，或将准确率字段换算为百分比。 */
function score(value: any, multiplier = 1) { return `${(Number(value || 0) * multiplier).toFixed(multiplier === 100 ? 1 : 2)}${multiplier === 100 ? '%' : ''}` }
/** 将后端指标键转换为简洁的基线对比标签。 */
function metricLabel(key: string) { return t(`evaluation.metrics.${key}`, key) }
/** 加载运行列表；尚未选择运行时自动查看首条记录。 */
async function loadRuns() {
  runsLoading.value = true
  try { const result = await api.get('/api/v1/resources/eval-runs', { page:1, size:200 }); runs.value = result.records || []; if (!selectedRunId.value && runs.value.length) await selectRun(runs.value[0]) }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { runsLoading.value = false }
}
/** 并发获取相互独立的评测选择器目录，减少首屏等待时间。 */
async function loadSupport() {
  const [a, v, m, c] = await Promise.all([api.get('/api/v1/resources/apps', { page:1, size:200 }), api.get('/api/v1/resources/prompt-versions', { page:1, size:200 }), api.get('/api/v1/resources/models', { page:1, size:200 }), api.get('/api/v1/resources/eval-cases', { page:1, size:500 })])
  apps.value = a.records || []; versions.value = v.records || []; models.value = m.records || []; cases.value = c.records || []
}
/** 选中运行后立即加载聚合指标和用例详情。 */
async function selectRun(run: any) { selectedRunId.value = run.eval_run_id; await loadDetail() }
/**
 * 刷新所选运行详情。CREATED 和 RUNNING 状态每 2.5 秒轮询；
 * 其他状态会清除定时器，使已完成评测停止请求数据。
 */
async function loadDetail() {
  if (!selectedRunId.value) return
  detailLoading.value = true
  try { detail.value = await api.get(`/api/v1/evaluations/runs/${selectedRunId.value}`); if (['CREATED','RUNNING'].includes(detail.value.state) && !timer) timer = setInterval(loadDetail, 2500); if (!['CREATED','RUNNING'].includes(detail.value.state) && timer) { clearInterval(timer); timer = null } }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { detailLoading.value = false }
}
/** 创建异步评测运行，并选中返回记录以启动后续轮询。 */
async function start() {
  starting.value = true
  try { const run = await api.post('/api/v1/evaluations/runs', { ...startForm, name:startForm.name || t('evaluation.defaultName', { time: new Date().toLocaleString() }) }); startDialog.value = false; await loadRuns(); await selectRun(run); ElMessage.success(t('evaluation.started')) }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { starting.value = false }
}
/** 打开只读用例详情，不改变当前选中的评测运行。 */
function openResult(row: any) { selectedResult.value = row; resultVisible.value = true }
/** 标注前重置复核输入，避免上一个用例的评论残留。 */
function openLabel(row: any) { selectedResult.value = row; Object.assign(labelForm, { label:'CORRECT', comment:'' }); labelDialog.value = true }
/** 保存人工标注并刷新详情，展示服务端确认后的值。 */
async function saveLabel() {
  try { await api.put(`/api/v1/evaluations/results/${selectedResult.value.result_id}/label`, { ...labelForm }); ElMessage.success(t('evaluation.labelSaved')); labelDialog.value = false; await loadDetail() }
  catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 将当前用例结果导出为带 BOM 的 UTF-8 CSV，以兼容 Excel。 */
function exportResults() {
  if (!detail.value?.results?.length) return ElMessage.warning(t('evaluation.noResults'))
  const headers = ['category','question','expected_answer','actual_answer','final_score','passed','latency_ms','failure_reason']
  // 转义内嵌引号，确保答案中的逗号和换行仍保留在同一 CSV 字段内。
  const rows = detail.value.results.map((row: any) => headers.map(key => `"${String(row[key] ?? '').replaceAll('"','""')}"`).join(','))
  const blob = new Blob(['\ufeff' + headers.join(',') + '\n' + rows.join('\n')], { type:'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob); const link = document.createElement('a'); link.href = url; link.download = `evaluation-${selectedRunId.value}.csv`; link.click(); URL.revokeObjectURL(url)
}
// 先加载选择器目录，使新建运行后可以立即选择应用和用例。
onMounted(async () => { await loadSupport(); await loadRuns() })
// 离开路由时停止轮询，避免已卸载页面继续请求详情。
onBeforeUnmount(() => { if (timer) clearInterval(timer) })
</script>
