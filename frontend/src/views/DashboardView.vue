<template>
  <!--
    运营概览。数量和趋势来自租户范围 API 查询；systemHealth 在演示版本中
    只是展示元数据，不能被视为真实实时监控结果。
  -->
  <div>
    <PageHeader :title="t('navigation.overview')" :subtitle="t('dashboard.subtitle')">
      <template #actions>
        <el-button :icon="Refresh" @click="load">{{ t('dashboard.refresh') }}</el-button>
        <el-button type="primary" :icon="ChatDotRound" @click="router.push('/chat')">{{ t('dashboard.openChat') }}</el-button>
      </template>
    </PageHeader>

    <!-- 所有摘要卡片来自同一仪表盘响应，因此共用一个加载状态。 -->
    <div v-loading="loading" class="stats-grid">
      <div v-for="stat in stats" :key="stat.label" class="stat-card" :style="{ '--stat-color': stat.color }">
        <div class="flex-between"><span class="stat-label">{{ stat.label }}</span><span class="stat-icon"><el-icon><component :is="stat.icon" /></el-icon></span></div>
        <div class="stat-value">{{ stat.value }}</div>
        <div class="stat-foot">{{ stat.foot }}</div>
      </div>
    </div>

    <div class="dashboard-grid">
      <el-card class="chart-card">
        <div class="flex-between"><h3 class="section-title">{{ t('dashboard.trend') }}</h3><el-tag effect="plain" size="small">{{ t('dashboard.lastSevenDays') }}</el-tag></div>
        <div ref="trendRef" class="chart"></div>
      </el-card>
      <el-card class="chart-card">
        <!-- 保留原有布局标题；接入真实健康探测前，数值仅供演示。 -->
        <div class="flex-between"><h3 class="section-title">{{ t('dashboard.health') }}</h3><span class="muted" style="font-size: 11px">{{ t('dashboard.realtime') }}</span></div>
        <div class="health-list mt-16">
          <div v-for="(value, key) in data.systemHealth" :key="key" class="health-row">
            <span>{{ t(`dashboard.services.${key}`) }}</span><StatusTag :value="value" />
          </div>
        </div>
        <h3 class="section-title mt-24">{{ t('dashboard.attention') }}</h3>
        <div class="health-list">
          <div v-for="alert in data.alerts" :key="alert.type" class="health-row">
            <span>{{ t(`dashboard.alerts.${alert.type}`, alert.title) }}</span><el-tag :type="alert.level === 'warning' ? 'warning' : 'info'" effect="plain" size="small">{{ alert.metric_value }}</el-tag>
          </div>
          <div v-if="!data.alerts?.length" class="empty-state">{{ t('dashboard.noAlerts') }}</div>
        </div>
      </el-card>
    </div>

    <el-card class="chart-card mt-24">
      <!-- 演示排行关联运行与用量事实表；生产报表应提前聚合以避免放大查询结果。 -->
      <div class="flex-between"><h3 class="section-title">{{ t('dashboard.activity') }}</h3><el-button text type="primary" @click="router.push('/apps')">{{ t('dashboard.manageApplications') }}</el-button></div>
      <div ref="rankingRef" class="chart"></div>
    </el-card>

    <div class="quick-grid">
      <div v-for="action in quickActions" :key="action.path" class="quick-action" @click="router.push(action.path)">
        <el-icon><component :is="action.icon" /></el-icon><strong>{{ t(action.label) }}</strong><span>{{ t(action.description) }}</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
/** 仪表盘展示层，呈现租户范围内的采用、用量、告警和排行数据。 */
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Refresh, ChatDotRound, Grid, Collection, Histogram, Lock } from '@element-plus/icons-vue'
import * as echarts from 'echarts'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import StatusTag from '../components/StatusTag.vue'
import { i18n } from '../i18n'

// 路由用于概览快捷入口；Vue 渲染 DOM 后，图表引用才能交给 ECharts 初始化。
const router = useRouter()
// i18n 组合函数提供响应式翻译，图表标签在语言变化后显式重绘。
const { t } = useI18n()
const loading = ref(false)
const trendRef = ref<HTMLElement>()
const rankingRef = ref<HTMLElement>()
// 保存图表实例，使刷新时能释放旧画布资源，避免内存泄漏。
let trendChart: echarts.ECharts | null = null
let rankingChart: echarts.ECharts | null = null
// 提供默认空结构，确保首次 API 响应返回前模板也能安全渲染。
const data = reactive<any>({ stats: {}, trend: [], ranking: [], alerts: [], systemHealth: {} })
// 快捷入口元数据全部使用翻译 key，语言切换时无需重新加载业务数据。
const quickActions = [
  { path: '/apps', label: 'dashboard.quickCreate', description: 'dashboard.quickCreateDescription', icon: 'Grid' },
  { path: '/knowledge', label: 'dashboard.quickKnowledge', description: 'dashboard.quickKnowledgeDescription', icon: 'Collection' },
  { path: '/evaluations', label: 'dashboard.quickEvaluation', description: 'dashboard.quickEvaluationDescription', icon: 'Histogram' },
  { path: '/governance', label: 'dashboard.quickGovernance', description: 'dashboard.quickGovernanceDescription', icon: 'Lock' }
]
// 统一数值格式，避免空值或 SQL 返回的数字字符串破坏卡片展示。
const stats = computed(() => [
  { label: t('dashboard.publishedAgents'), value: number(data.stats.publishedApps), foot: t('dashboard.activeApplications'), color: '#5b5bd6', icon: 'Grid' },
  { label: t('dashboard.totalRuns'), value: number(data.stats.runs), foot: t('dashboard.successRate', { value: data.stats.successRate || 0 }), color: '#0ea5e9', icon: 'ChatDotRound' },
  { label: t('dashboard.tokensConsumed'), value: compact(data.stats.tokens), foot: t('dashboard.modelCost', { value: number(data.stats.cost).toFixed(2) }), color: '#16a34a', icon: 'DataLine' },
  { label: t('dashboard.users'), value: number(data.stats.activeUsers), foot: t('dashboard.pending', { value: data.stats.pendingApprovals || 0 }), color: '#d97706', icon: 'User' }
])
/** 将可空 API 数值转换为有限的展示值。 */
function number(value: any) { return Number(value || 0) }
/** 缩写大额 Token 总数用于展示，不修改底层数据。 */
function compact(value: any) {
  const n = number(value)
  return n >= 1_000_000 ? `${(n / 1_000_000).toFixed(1)}M` : n >= 1000 ? `${(n / 1000).toFixed(1)}K` : String(n)
}
/** 获取仪表盘数据，等待 DOM 绑定完成后重建两个图表。 */
async function load() {
  loading.value = true
  try {
    Object.assign(data, await api.get('/api/v1/dashboard'))
    await nextTick()
    renderCharts()
  } catch (error: any) {
    ElMessage.error(error.localizedMessage || error.message)
  } finally {
    loading.value = false
  }
}
/** 使用当前数据重建图表实例，并释放旧画布资源。 */
function renderCharts() {
  trendChart?.dispose()
  rankingChart?.dispose()
  if (trendRef.value) {
    trendChart = echarts.init(trendRef.value)
    trendChart.setOption({
      tooltip: { trigger: 'axis' },
      grid: { left: 50, right: 20, top: 25, bottom: 35 },
      // 坐标轴仅显示 MM-DD，后端响应仍保留完整日期。
      xAxis: { type: 'category', boundaryGap: false, data: data.trend.map((item: any) => item.date.slice(5)), axisLine: { lineStyle: { color: '#e5e7eb' } } },
      yAxis: { type: 'value', splitLine: { lineStyle: { color: '#f0f1f5' } } },
      series: [
        { name: t('dashboard.tokens'), type: 'line', smooth: true, data: data.trend.map((item: any) => item.tokens), areaStyle: { color: new echarts.graphic.LinearGradient(0,0,0,1,[{offset:0,color:'rgba(91,91,214,.25)'},{offset:1,color:'rgba(91,91,214,0)'}]) }, lineStyle: { color: '#5b5bd6', width: 3 }, itemStyle: { color: '#5b5bd6' } },
        { name: t('dashboard.runsLabel'), type: 'bar', yAxisIndex: 0, data: data.trend.map((item: any) => item.runs), itemStyle: { color: '#c7d2fe', borderRadius: [4,4,0,0] }, barWidth: 18 }
      ]
    })
  }
  if (rankingRef.value) {
    rankingChart = echarts.init(rankingRef.value)
    rankingChart.setOption({
      tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
      grid: { left: 130, right: 30, top: 20, bottom: 30 },
      xAxis: { type: 'value', splitLine: { lineStyle: { color: '#f0f1f5' } } },
      // 反转分类顺序，使 API 排行中最靠前的应用显示在图表顶部。
      yAxis: { type: 'category', data: data.ranking.map((item: any) => item.app_name).reverse(), axisLine: { lineStyle: { color: '#e5e7eb' } } },
      series: [{ name: t('dashboard.runsLabel'), type: 'bar', data: data.ranking.map((item: any) => item.runs).reverse(), itemStyle: { color: '#5b5bd6', borderRadius: [0,6,6,0] }, barWidth: 22 }]
    })
  }
}
// 图表容器挂载后执行一次初始仪表盘请求。
onMounted(load)
// 语言变化只重绘已加载图表，不重复请求业务接口。
watch(() => i18n.global.locale.value, async () => {
  await nextTick()
  renderCharts()
})
</script>
