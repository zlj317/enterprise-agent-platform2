<template>
  <!-- 微服务版独立外壳：复用业务页面，但导航、环境标识和服务健康状态单独管理。 -->
  <div class="app-shell">
    <aside class="sidebar" :class="{ open: mobileOpen }">
      <div class="brand">
        <div class="brand-mark"><el-icon :size="22"><Cpu /></el-icon></div>
        <div>
          <div class="brand-title">Enterprise Agent</div>
          <div class="brand-sub">{{ t('common.microservices') }}</div>
        </div>
      </div>
      <el-menu :default-active="activePath" router>
        <el-menu-item-group v-for="group in visibleGroups" :key="group.title" :title="t(group.title)">
          <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path" :route="item.path">
            <el-icon><component :is="item.icon" /></el-icon>
            <span>{{ t(item.label) }}</span>
          </el-menu-item>
        </el-menu-item-group>
      </el-menu>
      <!-- 服务数量来自拓扑接口；接口不可达时明确显示未知，不伪造健康状态。 -->
      <div class="sidebar-footer">
        <div class="system-pill">
          <span class="pulse-dot" :class="{ offline: serviceHealth === 'DOWN' }"></span>
          <span>{{ t('common.microservices') }} · {{ healthyCount }}/10</span>
        </div>
      </div>
    </aside>

    <div v-if="mobileOpen" class="mobile-backdrop" @click="mobileOpen = false" />

    <section class="main-shell">
      <header class="topbar">
        <div class="topbar-left">
          <el-button class="mobile-menu" text :icon="Menu" @click="mobileOpen = true" />
          <div class="page-crumb">{{ t('common.console') }} <span>/</span> <strong>{{ currentTitle }}</strong></div>
        </div>
        <div class="topbar-right">
          <LocaleSwitch />
          <div class="tenant-chip"><el-icon><OfficeBuilding /></el-icon>{{ auth.user?.tenantName || t('common.tenant') }}</div>
          <el-popover placement="bottom-end" :width="320" trigger="click">
            <template #reference>
              <el-badge :value="notificationCount" :hidden="!notificationCount" type="danger">
                <el-button text :icon="Bell" circle />
              </el-badge>
            </template>
            <div class="health-list">
              <div class="health-row"><span>{{ t('common.pendingApprovals') }}</span><strong>{{ notificationCount }}</strong></div>
              <div class="health-row"><span>{{ t('common.serviceTopology') }}</span><StatusTag :value="serviceHealth" /></div>
              <div class="health-row"><span>{{ t('common.environment') }}</span><span class="muted">{{ environmentLabel }}</span></div>
            </div>
          </el-popover>
          <el-dropdown trigger="click" @command="handleCommand">
            <div class="user-trigger">
              <el-avatar :size="34" :style="{ background: 'linear-gradient(135deg,#5b5bd6,#818cf8)' }">
                {{ initials }}
              </el-avatar>
              <div>
                <div class="user-name">{{ auth.user?.displayName || auth.user?.username }}</div>
                <div class="user-role">{{ roleLabel }}</div>
              </div>
              <el-icon><ArrowDown /></el-icon>
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="profile">{{ t('common.profile') }}</el-dropdown-item>
                <el-dropdown-item command="logout" divided>{{ t('common.signOut') }}</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>
      <main class="page-content"><router-view /></main>
    </section>

    <el-drawer v-model="profileVisible" :title="t('common.profile')" size="380px">
      <el-descriptions :column="1" border>
        <el-descriptions-item :label="t('common.user')">{{ auth.user?.displayName }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.account')">{{ auth.user?.username }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.roles')">{{ auth.user?.roleCodes }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.tenant')">{{ auth.user?.tenantId }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.environment')">{{ environmentLabel }}</el-descriptions-item>
      </el-descriptions>
      <h3 class="section-title mt-24">{{ t('common.permissionScopes') }}</h3>
      <div class="flex gap-8" style="flex-wrap: wrap">
        <el-tag v-for="permission in auth.user?.permissions || []" :key="permission" effect="plain" size="small">{{ permission }}</el-tag>
        <el-tag v-if="auth.isSuperAdmin" type="warning" effect="plain">SUPER_ADMIN · {{ t('common.allPermissions') }}</el-tag>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ArrowDown, Bell, Cpu, Menu, OfficeBuilding } from '@element-plus/icons-vue'
import { api } from '@platform-ui/api/http'
import { useAuthStore } from '@platform-ui/stores/auth'
import LocaleSwitch from '@platform-ui/components/LocaleSwitch.vue'
import StatusTag from '@platform-ui/components/StatusTag.vue'

const auth = useAuthStore()
const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const mobileOpen = ref(false)
const profileVisible = ref(false)
const notificationCount = ref(0)
const healthyCount = ref(0)
const serviceHealth = ref('UNKNOWN')
const deploymentMode = ref('demo')
const activePath = computed(() => route.path)
const initials = computed(() => String(auth.user?.displayName || auth.user?.username || 'U').slice(0, 1).toUpperCase())
const roleLabel = computed(() => {
  const roles = String(auth.user?.roleCodes || '')
  if (roles.includes('SUPER_ADMIN')) return t('roles.SUPER_ADMIN')
  if (roles.includes('AUDITOR')) return t('roles.AUDITOR')
  if (roles.includes('TEACHER')) return t('roles.TEACHER')
  if (roles === 'OAUTH_CLIENT') return t('roles.OAUTH_CLIENT')
  return t('roles.default')
})
const environmentLabel = computed(() => deploymentMode.value === 'production'
  ? t('topology.production')
  : t('topology.demo'))

// 导航注册表新增微服务拓扑入口；权限仍仅控制显示，后端授权是最终边界。
const groups = [
  { title: 'navigation.workspace', items: [
    { path: '/dashboard', label: 'navigation.overview', icon: 'Odometer', permission: 'dashboard:view' },
    { path: '/apps', label: 'navigation.apps', icon: 'Grid', permission: 'agent:app:list' },
    { path: '/chat', label: 'navigation.chat', icon: 'ChatDotRound', permission: 'chat:use' }
  ] },
  { title: 'navigation.aiEngineering', items: [
    { path: '/knowledge', label: 'navigation.knowledge', icon: 'Collection', permission: 'kb:manage' },
    { path: '/prompts', label: 'navigation.prompts', icon: 'MagicStick', permission: 'prompt:manage' },
    { path: '/tools', label: 'navigation.tools', icon: 'Connection', permission: 'tool:manage' },
    { path: '/models', label: 'navigation.models', icon: 'Cpu', permission: 'model:manage' },
    { path: '/memory', label: 'navigation.memory', icon: 'Files', permission: 'memory:view' }
  ] },
  { title: 'navigation.qualityOperations', items: [
    { path: '/evaluations', label: 'navigation.evaluations', icon: 'Histogram', permission: 'eval:view' },
    { path: '/monitor', label: 'navigation.monitor', icon: 'DataLine', permission: 'monitor:run:view' },
    { path: '/topology', label: 'navigation.serviceTopology', icon: 'Share', permission: 'monitor:run:view' }
  ] },
  { title: 'navigation.governance', items: [
    { path: '/governance', label: 'navigation.governanceCenter', icon: 'Lock', permission: 'audit:log:query' }
  ] },
  { title: 'navigation.administration', items: [
    { path: '/resources', label: 'navigation.resources', icon: 'Management', permission: 'sys:user:manage' }
  ] }
]
const visibleGroups = computed(() => groups.map(group => ({
  ...group,
  items: group.items.filter(item => auth.hasPermission(item.permission))
})).filter(group => group.items.length))
const currentTitle = computed(() => {
  const key = groups.flatMap(group => group.items).find(item => item.path === route.path)?.label
  return key ? t(key) : t('navigation.overview')
})

function handleCommand(command: string) {
  if (command === 'logout') {
    auth.logout()
    router.push('/login')
  } else {
    profileVisible.value = true
  }
}

// 顶栏只加载轻量摘要；完整拓扑与中间件状态由独立页面按需刷新。
onMounted(async () => {
  try {
    // 演示环境在单页上限内统计待审批状态；生产环境应改用服务端专用计数接口。
    const approvals = await api.get('/api/v1/resources/approvals', { page: 1, size: 500 })
    notificationCount.value = (approvals.records || []).filter((item: any) => item.state === 'PENDING').length
  } catch {
    notificationCount.value = 0
  }
  if (!auth.hasPermission('monitor:run:view')) return
  try {
    const topology = await api.get('/api/v1/system/topology')
    healthyCount.value = Number(topology.healthyCount || 0)
    serviceHealth.value = healthyCount.value >= 10 ? 'HEALTHY' : healthyCount.value > 0 ? 'DEGRADED' : 'DOWN'
    deploymentMode.value = topology.deploymentMode || 'demo'
  } catch {
    healthyCount.value = 0
    serviceHealth.value = 'DOWN'
  }
})
</script>

<style scoped>
.mobile-backdrop { position: fixed; inset: 0; z-index: 25; background: rgba(17,24,39,.45); backdrop-filter: blur(2px); }
/* 未知与离线状态使用灰色，避免把网络不可达误显示为业务失败。 */
.system-pill .pulse-dot.offline { background: #94a3b8; box-shadow: none; }
@media (max-width: 900px) { .sidebar.open { box-shadow: 20px 0 60px rgba(0,0,0,.25); } }
</style>
