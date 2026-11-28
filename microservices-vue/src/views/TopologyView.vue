<template>
  <!-- 拓扑页同时呈现静态架构契约与网关实时探测结果，避免把配置存在误写成运行健康。 -->
  <div class="topology-page">
    <div class="topology-hero">
      <div>
        <h1>{{ t('topology.title') }}</h1>
        <p>{{ t('topology.subtitle') }}</p>
      </div>
      <div class="topology-meta">
        <el-tag :type="deploymentMode === 'production' ? 'success' : 'warning'" effect="light">
          {{ deploymentMode === 'production' ? t('topology.production') : t('topology.demo') }}
        </el-tag>
        <el-button type="primary" :icon="Refresh" :loading="loading" @click="loadTopology">
          {{ t('topology.refresh') }}
        </el-button>
      </div>
    </div>

    <div class="metric-grid">
      <div class="metric-card"><div class="metric-label">{{ t('topology.deploymentUnits') }}</div><div class="metric-value">10</div></div>
      <div class="metric-card"><div class="metric-label">{{ t('topology.domainServices') }}</div><div class="metric-value">8</div></div>
      <div class="metric-card"><div class="metric-label">{{ t('topology.middleware') }}</div><div class="metric-value">8</div></div>
      <div class="metric-card"><div class="metric-label">{{ t('topology.healthyServices') }}</div><div class="metric-value">{{ healthyCount }}<small>/ 10</small></div></div>
    </div>

    <section class="panel">
      <div class="panel-heading">
        <div><h2>{{ t('topology.gateway') }}</h2><p>{{ t('topology.gatewayCopy') }}</p></div>
        <StatusTag :value="overallStatus" />
      </div>
      <div class="architecture-canvas">
        <div class="arch-flow">
          <div class="arch-node edge-node">
            <h3><el-icon><Monitor /></el-icon>{{ t('topology.edge') }}</h3>
            <p>Browser → Nginx<br />microservices-vue · :5174</p>
          </div>
          <div class="arch-arrow">→<small>HTTPS<br />same origin</small></div>
          <div class="arch-node gateway-node">
            <h3><el-icon><Connection /></el-icon>enterprise-agent-gateway</h3>
            <p>:18080<br />JWT · context · route</p>
          </div>
          <div class="arch-arrow">→<small>{{ t('topology.syncCall') }}<br />REST / SSE</small></div>
          <div class="arch-node core-node">
            <h3><el-icon><Cpu /></el-icon>enterprise-agent-core</h3>
            <p>{{ t('topology.coreCopy') }}</p>
          </div>
          <div class="arch-arrow">⇄<small>{{ t('topology.syncCall') }}<br />signed API</small></div>
          <div class="domain-stack">
            <div class="arch-node" v-for="service in domainServices" :key="service.name">
              <h3>{{ service.name }}</h3>
              <p>{{ roleLabel(service.role) }}</p>
            </div>
          </div>
        </div>
        <div class="event-bus">
          <strong>RocketMQ · Outbox / Inbox</strong>
          {{ t('topology.asyncEvent') }} · {{ t('topology.serviceLayerCopy') }}
        </div>
      </div>
    </section>

    <section class="panel">
      <div class="panel-heading">
        <div><h2>{{ t('topology.services') }}</h2><p>{{ t('topology.servicesCopy') }}</p></div>
        <span class="muted" style="font-size: 11px">{{ t('topology.lastChecked') }}: {{ checkedAt || '—' }}</span>
      </div>
      <div class="service-grid">
        <article class="service-card" v-for="service in services" :key="service.name">
          <div class="service-top"><h3>{{ service.name }}</h3><StatusTag :value="service.status" /></div>
          <p>{{ roleLabel(service.role) }}</p>
          <div class="service-foot"><span>port {{ service.port }}</span><span>{{ service.latencyMs == null ? '—' : service.latencyMs + ' ms' }}</span></div>
        </article>
      </div>
    </section>

    <section class="panel">
      <div class="panel-heading">
        <div><h2>{{ t('topology.middlewareStatus') }}</h2><p>{{ t('topology.middlewareStatusCopy') }}</p></div>
      </div>
      <div class="middleware-grid">
        <article class="middleware-card" v-for="item in middleware" :key="item.name">
          <div class="middleware-top">
            <h3>{{ item.name }}</h3>
            <StatusTag :value="item.status" :label="item.status === 'CONFIGURED' ? t('common.configured') : undefined" />
          </div>
          <div class="mono">{{ item.version }} · {{ item.protocol }}</div>
          <p>{{ item.endpoint || '—' }}</p>
        </article>
      </div>
    </section>

    <div class="two-column">
      <section class="panel">
        <div class="panel-heading">
          <div><h2>{{ t('topology.ownershipTitle') }}</h2><p>{{ t('topology.ownershipCopy') }}</p></div>
        </div>
        <table class="ownership-table">
          <thead><tr><th>{{ t('topology.table') }}</th><th>{{ t('topology.writer') }}</th><th>{{ t('topology.note') }}</th></tr></thead>
          <tbody>
            <tr v-for="row in ownership" :key="row.tables">
              <td>{{ row.tables }}</td><td><strong>{{ row.writer }}</strong></td><td>{{ row.note }}</td>
            </tr>
          </tbody>
        </table>
      </section>
      <section class="panel">
        <div class="panel-heading"><div><h2>{{ t('topology.eventTitle') }}</h2><p>{{ t('topology.eventCopy') }}</p></div></div>
        <div class="event-list"><span class="event-chip" v-for="event in events" :key="event">{{ event }}</span></div>
      </section>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Connection, Cpu, Monitor, Refresh } from '@element-plus/icons-vue'
import { api } from '@platform-ui/api/http'
import StatusTag from '@platform-ui/components/StatusTag.vue'

const { t, locale } = useI18n()
const loading = ref(false)
const checkedAt = ref('')
const deploymentMode = ref('demo')
const services = ref<any[]>([])
const middleware = ref<any[]>([])

// 网关不可达时仍保留完整架构骨架，但所有健康状态明确回退为 UNKNOWN。
const fallbackServices = [
  { name: 'enterprise-agent-iam', role: 'IDENTITY', port: 18101, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-core', role: 'ORCHESTRATION', port: 18102, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-mcp', role: 'TOOLS', port: 18103, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-rag', role: 'KNOWLEDGE', port: 18104, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-llm', role: 'MODELS', port: 18105, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-audit', role: 'SECURITY', port: 18106, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-quota', role: 'QUOTA', port: 18107, status: 'UNKNOWN', latencyMs: null },
  { name: 'enterprise-agent-scheduler', role: 'SCHEDULING', port: 18108, status: 'UNKNOWN', latencyMs: null }
]
const fallbackMiddleware = [
  { name: 'MySQL', version: '8.4', protocol: 'TCP', endpoint: '', status: 'UNKNOWN' },
  { name: 'Redis', version: '8', protocol: 'RESP', endpoint: '', status: 'UNKNOWN' },
  { name: 'RocketMQ', version: '5.5.1', protocol: 'TCP', endpoint: '', status: 'UNKNOWN' },
  { name: 'MinIO', version: '8.6.0', protocol: 'S3', endpoint: '', status: 'UNKNOWN' },
  { name: 'Nacos', version: '3.3.0', protocol: 'HTTP', endpoint: '', status: 'UNKNOWN' },
  { name: 'SkyWalking', version: '11.1.0', protocol: 'HTTP', endpoint: '', status: 'UNKNOWN' },
  { name: 'Prometheus', version: '3.x', protocol: 'HTTP', endpoint: '', status: 'UNKNOWN' },
  { name: 'Grafana', version: '12.x', protocol: 'HTTP', endpoint: '', status: 'UNKNOWN' }
]

const domainServices = computed(() => services.value.filter(service => service.name !== 'enterprise-agent-core'))
const healthyCount = computed(() => {
  // 当前页面能加载说明前端存活；拓扑接口成功返回说明网关存活，其余八个由实时探测决定。
  const backendHealthy = services.value.filter(service => service.status === 'HEALTHY').length
  return Math.min(10, backendHealthy + (topologyLoaded.value ? 2 : 1))
})
const topologyLoaded = ref(false)
const overallStatus = computed(() => healthyCount.value >= 10 ? 'HEALTHY' : healthyCount.value > 0 ? 'DEGRADED' : 'DOWN')

const ownership = computed(() => [
  { tables: 'sys_tenant / sys_user / sys_role / sys_approval', writer: 'enterprise-agent-iam', note: locale.value === 'zh-CN' ? '身份、权限与审批状态' : 'Identity, permissions and approvals' },
  { tables: 'agt_app / agt_session / agt_run / agt_step / agt_memory', writer: 'enterprise-agent-core', note: locale.value === 'zh-CN' ? '唯一编排主控与运行事件' : 'Sole orchestration core and run events' },
  { tables: 'agt_mcp_server / agt_tool / sys_tool_grant', writer: 'enterprise-agent-mcp', note: locale.value === 'zh-CN' ? '工具治理与临时授权' : 'Tool governance and temporary grants' },
  { tables: 'agt_dataset / agt_document / agt_chunk', writer: 'enterprise-agent-rag', note: locale.value === 'zh-CN' ? '知识、解析与检索' : 'Knowledge, parsing and retrieval' },
  { tables: 'agt_model / agt_token_usage', writer: 'enterprise-agent-llm', note: locale.value === 'zh-CN' ? '模型路由与用量明细' : 'Model routing and usage ledger' },
  { tables: 'agt_audit_log / agt_risk_hit / agt_export_log', writer: 'enterprise-agent-audit', note: locale.value === 'zh-CN' ? '审计、风控与导出' : 'Audit, risk and export' },
  { tables: 'agt_quota / agt_bill', writer: 'enterprise-agent-quota', note: locale.value === 'zh-CN' ? '配额、账单与聚合投影' : 'Quota, billing and projections' },
  { tables: 'agt_workflow_task / agt_webhook', writer: 'enterprise-agent-scheduler', note: locale.value === 'zh-CN' ? '任务、报表与投递' : 'Jobs, reports and delivery' }
])
const events = [
  'agent.run.requested.v1', 'agent.run.completed.v1', 'rag.document.requested.v1',
  'model.usage.v1', 'quota.settled.v1', 'approval.decided.v1',
  'tool.grant.materialized.v1', 'audit.recorded.v1'
]

/** 服务角色使用稳定机器码，界面文案按当前语言即时转换。 */
function roleLabel(role: string): string {
  const chinese = locale.value === 'zh-CN'
  const labels: Record<string, [string, string]> = {
    IDENTITY: ['身份与审批', 'Identity and approvals'],
    ORCHESTRATION: ['Agent 编排与评测', 'Agent orchestration and evaluation'],
    TOOLS: ['MCP 工具与授权', 'MCP tools and grants'],
    KNOWLEDGE: ['知识库与检索', 'Knowledge and retrieval'],
    MODELS: ['模型路由与用量', 'Model routing and usage'],
    SECURITY: ['审计、风控与合规', 'Audit, risk and compliance'],
    QUOTA: ['配额与账单', 'Quota and billing'],
    SCHEDULING: ['调度、报表与 Webhook', 'Scheduling, reports and webhooks']
  }
  const pair = labels[role] || [role, role]
  return chinese ? pair[0] : pair[1]
}

/** 从网关获取实时快照；失败时保留静态拓扑并显示真实降级状态。 */
async function loadTopology() {
  loading.value = true
  try {
    const data = await api.get('/api/v1/system/topology')
    services.value = Array.isArray(data.services) ? data.services : fallbackServices
    middleware.value = Array.isArray(data.middleware) ? data.middleware : fallbackMiddleware
    deploymentMode.value = data.deploymentMode || 'demo'
    checkedAt.value = data.generatedAt ? new Date(data.generatedAt).toLocaleTimeString() : ''
    topologyLoaded.value = true
    ElMessage.success(t('topology.refreshed', { time: checkedAt.value }))
  } catch (error: any) {
    services.value = fallbackServices
    middleware.value = fallbackMiddleware
    checkedAt.value = ''
    topologyLoaded.value = false
    ElMessage.error(error.localizedMessage || t('topology.refreshFailed'))
  } finally {
    loading.value = false
  }
}

onMounted(loadTopology)
</script>
