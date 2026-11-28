<template>
  <!-- 已认证用户使用的桌面端与移动端外壳；路由守卫负责拦截未登录访问。 -->
  <div class="app-shell">
    <aside class="sidebar" :class="{ open: mobileOpen }">
      <div class="brand">
        <div class="brand-mark"><el-icon :size="22"><Cpu /></el-icon></div>
        <div>
          <div class="brand-title">Enterprise Agent</div>
          <div class="brand-sub">{{ t('app.subtitle') }}</div>
        </div>
      </div>
      <!-- 菜单显隐只改善使用体验；每个 API 仍会由后端独立执行权限校验。 -->
      <el-menu :default-active="activePath" router>
        <el-menu-item-group v-for="group in visibleGroups" :key="group.title" :title="t(group.title)">
          <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path" :route="item.path">
            <el-icon><component :is="item.icon" /></el-icon>
            <span>{{ t(item.label) }}</span>
          </el-menu-item>
        </el-menu-item-group>
      </el-menu>
      <!-- 当前服务状态仅为演示展示，不代表真实基础设施探测结果。 -->
      <div class="sidebar-footer">
        <div class="system-pill"><span class="pulse-dot"></span><span>{{ t('common.allServices') }}</span></div>
      </div>
    </aside>

    <!-- 点击移动端抽屉外的遮罩将其关闭，并恢复页面交互。 -->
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
          <!-- 仅查询待审批总数；审计链和环境标签属于演示元数据。 -->
          <el-popover placement="bottom-end" :width="300" trigger="click">
            <template #reference>
              <el-badge :value="notificationCount" :hidden="!notificationCount" type="danger">
                <el-button text :icon="Bell" circle />
              </el-badge>
            </template>
            <div class="health-list">
              <div class="health-row"><span>{{ t('common.pendingApprovals') }}</span><strong>{{ notificationCount }}</strong></div>
              <div class="health-row"><span>{{ t('common.auditChain') }}</span><StatusTag value="SUCCESS" :label="t('common.verified')" /></div>
              <div class="health-row"><span>{{ t('common.environment') }}</span><span class="muted">{{ t('common.demo') }}</span></div>
            </div>
          </el-popover>
          <el-dropdown trigger="click" @command="handleCommand">
            <div class="user-trigger">
              <el-avatar :size="34" :style="{ background: 'linear-gradient(135deg,#5b5bd6,#818cf8)' }">
                {{ initials }}
              </el-avatar>
              <div><div class="user-name">{{ auth.user?.displayName || auth.user?.username }}</div><div class="user-role">{{ roleLabel }}</div></div>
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
      <!-- 子路由页面统一继承此已认证布局。 -->
      <main class="page-content"><router-view /></main>
    </section>

    <!-- 展示缓存的用户身份信息；这些前端数据不能作为授权依据。 -->
    <el-drawer v-model="profileVisible" :title="t('common.profile')" size="380px">
      <el-descriptions :column="1" border>
        <el-descriptions-item :label="t('common.user')">{{ auth.user?.displayName }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.account')">{{ auth.user?.username }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.roles')">{{ auth.user?.roleCodes }}</el-descriptions-item>
        <el-descriptions-item :label="t('common.tenant')">{{ auth.user?.tenantId }}</el-descriptions-item>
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
/**
 * 应用主布局：按权限过滤导航、展示用户身份摘要和待审批角标。
 * 后端 PermissionService 始终是真正的安全授权边界。
 */
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ArrowDown, Bell, Cpu, Menu, OfficeBuilding } from '@element-plus/icons-vue'
import { api } from '../api/http'
import { useAuthStore } from '../stores/auth'
import LocaleSwitch from '../components/LocaleSwitch.vue'
import StatusTag from '../components/StatusTag.vue'

// Pinia 提供缓存身份和界面权限辅助方法，路由状态用于驱动当前导航高亮。
const auth = useAuthStore()
const { t } = useI18n()
const route = useRoute()
const router = useRouter()
// 移动菜单与个人信息抽屉的显隐仅属于当前布局实例。
const mobileOpen = ref(false)
const profileVisible = ref(false)
// 待审批角标只在挂载时加载一次；生产环境应定期刷新或订阅实时事件。
const notificationCount = ref(0)
// 使用当前路由路径保持菜单高亮与浏览器历史导航同步。
const activePath = computed(() => route.path)
const initials = computed(() => String(auth.user?.displayName || auth.user?.username || 'U').slice(0, 1).toUpperCase())
// 根据演示角色代码生成友好名称，该映射本身不授予任何权限。
const roleLabel = computed(() => {
  const roles = String(auth.user?.roleCodes || '')
  if (roles.includes('SUPER_ADMIN')) return t('roles.SUPER_ADMIN')
  if (roles.includes('AUDITOR')) return t('roles.AUDITOR')
  if (roles.includes('TEACHER')) return t('roles.TEACHER')
  if (roles === 'OAUTH_CLIENT') return t('roles.OAUTH_CLIENT')
  return t('roles.default')
})

// 静态导航注册表集中维护路由、图标和所需权限，便于统一审计与调整。
const groups = [
  { title: 'navigation.workspace', items: [
    { path: '/dashboard', label: 'navigation.overview', icon: 'Odometer', permission: 'dashboard:view' },
    { path: '/apps', label: 'navigation.apps', icon: 'Grid', permission: 'agent:app:list' },
    { path: '/chat', label: 'navigation.chat', icon: 'ChatDotRound', permission: 'chat:use' }
  ]},
  { title: 'navigation.aiEngineering', items: [
    { path: '/knowledge', label: 'navigation.knowledge', icon: 'Collection', permission: 'kb:manage' },
    { path: '/prompts', label: 'navigation.prompts', icon: 'MagicStick', permission: 'prompt:manage' },
    { path: '/tools', label: 'navigation.tools', icon: 'Connection', permission: 'tool:manage' },
    { path: '/models', label: 'navigation.models', icon: 'Cpu', permission: 'model:manage' },
    { path: '/memory', label: 'navigation.memory', icon: 'Files', permission: 'memory:view' }
  ]},
  { title: 'navigation.qualityOperations', items: [
    { path: '/evaluations', label: 'navigation.evaluations', icon: 'Histogram', permission: 'eval:view' },
    { path: '/monitor', label: 'navigation.monitor', icon: 'DataLine', permission: 'monitor:run:view' }
  ]},
  { title: 'navigation.governance', items: [
    { path: '/governance', label: 'navigation.governanceCenter', icon: 'Lock', permission: 'audit:log:query' }
  ]},
  { title: 'navigation.administration', items: [
    { path: '/resources', label: 'navigation.resources', icon: 'Management', permission: 'sys:user:manage' }
  ]}
]
// 隐藏无权限链接并移除空分组；直接访问 URL 时仍由 API 执行授权校验。
const visibleGroups = computed(() => groups.map(group => ({
  ...group,
  items: group.items.filter(item => auth.hasPermission(item.permission))
})).filter(group => group.items.length))
const currentTitle = computed(() => {
  const key = groups.flatMap(group => group.items).find(item => item.path === route.path)?.label
  return key ? t(key) : t('navigation.overview')
})

/** 执行账户菜单操作；本地退出登录后返回登录页。 */
function handleCommand(command: string) {
  if (command === 'logout') {
    auth.logout()
    router.push('/login')
  } else {
    profileVisible.value = true
  }
}

// 演示环境在单页上限内统计待审批状态；生产环境应改用服务端专用计数接口。
onMounted(async () => {
  try {
    const result = await api.get('/api/v1/resources/approvals', { page: 1, size: 500 })
    notificationCount.value = (result.records || []).filter((item: any) => item.state === 'PENDING').length
  } catch {
    notificationCount.value = 0
  }
})
</script>

<style scoped>
/* 作用域遮罩样式仅作用于当前组件，避免移动端规则影响子路由页面。 */
.mobile-backdrop { position: fixed; inset: 0; z-index: 25; background: rgba(17,24,39,.45); backdrop-filter: blur(2px); }
@media (max-width: 900px) { .sidebar.open { box-shadow: 20px 0 60px rgba(0,0,0,.25); } }
</style>
