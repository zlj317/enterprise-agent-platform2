<template>
  <!-- 只读运行记录、工作流控制和单次运行执行轨迹。 -->
  <div>
    <PageHeader :title="t('navigation.monitor')" :subtitle="t('monitor.subtitle')">
      <template #actions><el-button :icon="Refresh" @click="refresh">{{ t('common.refresh') }}</el-button></template>
    </PageHeader>

    <!-- 指标只汇总本页面加载的数量有上限的运行列表。 -->
    <div class="metric-strip">
      <div class="metric-box"><span>{{ t('monitor.totalRuns') }}</span><strong>{{ runs.length }}</strong></div>
      <div class="metric-box"><span>{{ t('monitor.successfulRuns') }}</span><strong>{{ successRate }}%</strong></div>
      <div class="metric-box"><span>{{ t('monitor.tokensProcessed') }}</span><strong>{{ compact(tokens) }}</strong></div>
    </div>

    <el-card class="tabs-card">
      <el-tabs v-model="tab">
        <!-- 轨迹通过专用运行详情接口加载，返回按顺序排列的执行步骤。 -->
        <el-tab-pane :label="t('monitor.runs')" name="runs">
          <ResourceManager resource="runs" id-key="run_id" :editable="false" :deletable="false" :creatable="false" :columns="runColumns">
            <template #state="{ row }"><StatusTag :value="row.state" /></template>
            <template #actions="{ row }"><el-button link type="primary" @click="openRun(row)">{{ t('monitor.trace') }}</el-button></template>
          </ResourceManager>
        </el-tab-pane>
        <el-tab-pane :label="t('monitor.sessions')" name="sessions"><ResourceManager resource="sessions" id-key="session_id" :editable="false" :deletable="false" :creatable="false" :columns="sessionColumns" /></el-tab-pane>
        <el-tab-pane :label="t('monitor.messages')" name="messages"><ResourceManager resource="messages" id-key="msg_id" :editable="false" :deletable="false" :creatable="false" :columns="messageColumns"><template #role="{ row }"><StatusTag :value="row.role" /></template></ResourceManager></el-tab-pane>
        <el-tab-pane :label="t('monitor.toolInvocations')" name="tools"><ResourceManager resource="tool-logs" id-key="log_id" :editable="false" :deletable="false" :creatable="false" :columns="toolColumns"><template #status="{ row }"><StatusTag :value="row.status" /></template></ResourceManager></el-tab-pane>
        <el-tab-pane :label="t('monitor.tokenUsage')" name="tokens"><ResourceManager resource="token-usage" id-key="usage_id" :editable="false" :deletable="false" :creatable="false" :columns="usageColumns" /></el-tab-pane>
        <!-- 任务操作复用 KnowledgeView 的协作式暂停、恢复和取消流程。 -->
        <el-tab-pane :label="t('monitor.workflowTasks')" name="workflows"><ResourceManager resource="workflow-tasks" id-key="task_id" :editable="false" :deletable="false" :creatable="false" :columns="workflowColumns"><template #state="{ row }"><StatusTag :value="row.state" /></template><template #actions="{ row }"><el-button link type="primary" @click="taskAction(row, 'pause')" v-if="row.state === 'RUNNING'">{{ t('common.pause') }}</el-button><el-button link type="primary" @click="taskAction(row, 'resume')" v-if="row.state === 'PAUSED'">{{ t('common.resume') }}</el-button><el-button link type="danger" @click="taskAction(row, 'cancel')" v-if="['RUNNING','PAUSED'].includes(row.state)">{{ t('common.cancel') }}</el-button></template></ResourceManager></el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- 轨迹内容通过文本插值或 pre 标签展示，绝不作为 HTML 执行。 -->
    <el-drawer v-model="traceVisible" :title="t('monitor.traceTitle', { id: selectedRun?.run_id || '' })" size="780px">
      <template v-if="trace">
        <div class="metric-strip"><div class="metric-box"><span>{{ t('common.status') }}</span><strong><StatusTag :value="trace.state" /></strong></div><div class="metric-box"><span>{{ t('monitor.latency') }}</span><strong>{{ trace.cost_ms }} ms</strong></div><div class="metric-box"><span>{{ t('monitor.iterations') }}</span><strong>{{ trace.iterations }}</strong></div></div>
        <el-descriptions :column="2" border><el-descriptions-item :label="t('apps.application')">{{ trace.app_id }}</el-descriptions-item><el-descriptions-item :label="t('common.model')">{{ trace.model_code }}</el-descriptions-item><el-descriptions-item :label="t('monitor.promptTokens')">{{ trace.prompt_tokens }}</el-descriptions-item><el-descriptions-item :label="t('monitor.completionTokens')">{{ trace.completion_tokens }}</el-descriptions-item><el-descriptions-item :label="t('monitor.traceId')">{{ trace.trace_id }}</el-descriptions-item><el-descriptions-item :label="t('monitor.session')">{{ trace.session_id }}</el-descriptions-item></el-descriptions>
        <h3 class="section-title mt-24">{{ t('monitor.input') }}</h3><div class="output-panel">{{ trace.input_text }}</div>
        <h3 class="section-title mt-24">{{ t('monitor.output') }}</h3><div class="trace-output">{{ trace.output_text || t('monitor.noOutput') }}</div>
        <!-- 步骤顺序和耗时来自已持久化的运行检查点。 -->
        <h3 class="section-title mt-24">{{ t('monitor.executionSteps') }}</h3>
        <el-timeline>
          <el-timeline-item v-for="step in trace.steps" :key="step.step_id" :timestamp="t('monitor.stepTimestamp', { step: step.step_no, ms: step.cost_ms })" :type="step.status === 'ERROR' ? 'danger' : 'primary'">
            <strong>{{ step.step_type }}</strong><StatusTag :value="step.status" />
            <pre class="trace-pre">{{ step.output_json || step.output || step.output_text || '' }}</pre>
          </el-timeline-item>
        </el-timeline>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
/** 运行可观测性控制台，展示有上限的记录、工作流操作和运行轨迹。 */
import { computed, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'
import ResourceManager from '../components/ResourceManager.vue'

// 列元数据使用共享字段 key，ResourceManager 会在语言切换后重新解析。
const { t } = useI18n()

// 每个通用标签挂载独立的只读 ResourceManager，并单独加载数据。
const tab = ref('runs')
const runs = ref<any[]>([])
const selectedRun = ref<any>(null)
const trace = ref<any>(null)
const traceVisible = ref(false)
// 成功率只按已加载运行页计算，不代表全部历史运行。
const successRate = computed(() => runs.value.length ? Math.round(runs.value.filter(run => run.state === 'SUCCESS').length / runs.value.length * 100) : 0)
// 求和前将 SQL 数字字符串转换为 Number，避免发生字符串拼接。
const tokens = computed(() => runs.value.reduce((sum, run) => sum + Number(run.prompt_tokens || 0) + Number(run.completion_tokens || 0), 0))
/** 缩写大额 Token 总数用于展示，不修改源数据。 */
function compact(value: number) { return value >= 1000000 ? `${(value / 1000000).toFixed(1)}M` : value >= 1000 ? `${(value / 1000).toFixed(1)}K` : String(value) }
// 列配置为较宽 ID 保留固定宽度，同时允许重要文本列自适应伸展。
const runColumns = [{ prop:'run_id', label:'fields.run_id', width:170 }, { prop:'app_id', label:'fields.app_id', width:90 }, { prop:'state', label:'fields.state', width:110 }, { prop:'model_code', label:'fields.model_code', width:140 }, { prop:'prompt_tokens', label:'monitor.promptShort', width:90 }, { prop:'completion_tokens', label:'monitor.outputShort', width:90 }, { prop:'cost_ms', label:'fields.cost_ms', width:100 }, { prop:'start_time', label:'fields.start_time', width:180 }]
const sessionColumns = [{ prop:'session_id', label:'fields.session_id', width:170 }, { prop:'title', label:'fields.title', minWidth:190 }, { prop:'app_id', label:'fields.app_id', width:90 }, { prop:'user_id', label:'fields.user_id', width:100 }, { prop:'msg_count', label:'fields.msg_count', width:100 }, { prop:'last_active_time', label:'fields.last_active_time', width:180 }]
const messageColumns = [{ prop:'msg_id', label:'fields.msg_id', width:170 }, { prop:'session_id', label:'fields.session_id', width:170 }, { prop:'role', label:'fields.role', width:110 }, { prop:'content', label:'fields.content', minWidth:320 }, { prop:'token_count', label:'fields.token_count', width:90 }, { prop:'feedback', label:'fields.feedback', width:90 }]
const toolColumns = [{ prop:'tool_code', label:'fields.tool_code', minWidth:170 }, { prop:'run_id', label:'fields.run_id', width:170 }, { prop:'status', label:'common.status', width:110 }, { prop:'cost_ms', label:'fields.cost_ms', width:100 }, { prop:'retry_count', label:'fields.retry_count', width:90 }, { prop:'create_time', label:'common.time', width:180 }]
const usageColumns = [{ prop:'usage_id', label:'fields.usage_id', width:170 }, { prop:'app_id', label:'fields.app_id', width:90 }, { prop:'model_code', label:'fields.model_code', width:140 }, { prop:'prompt_tokens', label:'monitor.promptShort', width:100 }, { prop:'completion_tokens', label:'monitor.outputShort', width:100 }, { prop:'cost_amount', label:'fields.cost_amount', width:100 }, { prop:'stat_date', label:'fields.stat_date', width:130 }]
const workflowColumns = [{ prop:'task_id', label:'fields.task_id', width:170 }, { prop:'task_type', label:'fields.task_type', width:170 }, { prop:'state', label:'fields.state', width:130 }, { prop:'progress', label:'fields.progress', width:110 }, { prop:'done_items', label:'fields.done_items', width:90 }, { prop:'failed_items', label:'fields.failed_items', width:90 }, { prop:'total_items', label:'fields.total_items', width:90 }]
/** 加载数量有上限的运行页用于摘要指标；详细表格由 ResourceManager 加载。 */
async function loadStats() { const result = await api.get('/api/v1/resources/runs', { page:1, size:500 }); runs.value = result.records || [] }
/** 刷新摘要指标并提示完成，不重新加载每个通用标签页。 */
async function refresh() { await loadStats(); ElMessage.success(t('monitor.refreshed')) }
/** 立即打开轨迹抽屉，再从已授权的详情接口填充数据。 */
async function openRun(row: any) { selectedRun.value = row; traceVisible.value = true; try { trace.value = await api.get(`/api/v1/agent/runs/${row.run_id}`) } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } }
/** 发送协作式工作流命令；用户可刷新表格查看最新状态。 */
async function taskAction(row: any, action: string) { try { await api.post(`/api/v1/workflows/${row.task_id}/${action}`, {}); ElMessage.success(t(`workflow.${action}`)) } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } }
// 进入页面时加载摘要指标；各记录列表在对应标签渲染时加载。
onMounted(loadStats)
</script>
