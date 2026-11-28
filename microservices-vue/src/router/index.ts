import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '@platform-ui/stores/auth'

// 13 个成熟业务页面只读复用；微服务专属外壳与拓扑页保留在本工程内。
const routes: RouteRecordRaw[] = [
  { path: '/login', component: () => import('@platform-ui/views/LoginView.vue'), meta: { public: true } },
  {
    path: '/',
    component: () => import('../layouts/MicroservicesShell.vue'),
    children: [
      { path: '', redirect: '/dashboard' },
      { path: 'dashboard', component: () => import('@platform-ui/views/DashboardView.vue') },
      { path: 'apps', component: () => import('@platform-ui/views/AgentAppsView.vue') },
      { path: 'chat', component: () => import('@platform-ui/views/ChatView.vue') },
      { path: 'knowledge', component: () => import('@platform-ui/views/KnowledgeView.vue') },
      { path: 'prompts', component: () => import('@platform-ui/views/PromptStudioView.vue') },
      { path: 'tools', component: () => import('@platform-ui/views/ToolsView.vue') },
      { path: 'models', component: () => import('@platform-ui/views/ModelsView.vue') },
      { path: 'memory', component: () => import('@platform-ui/views/MemoryView.vue') },
      { path: 'evaluations', component: () => import('@platform-ui/views/EvaluationView.vue') },
      { path: 'monitor', component: () => import('@platform-ui/views/MonitorView.vue') },
      { path: 'governance', component: () => import('@platform-ui/views/GovernanceView.vue') },
      { path: 'resources', component: () => import('@platform-ui/views/ResourcesView.vue') },
      { path: 'topology', component: () => import('../views/TopologyView.vue') }
    ]
  },
  { path: '/:pathMatch(.*)*', redirect: '/dashboard' }
]

// History 模式依赖 Vite 或 Nginx 回退，保证刷新深层路由时仍返回 SPA 入口。
const router = createRouter({ history: createWebHistory(), routes })

// 浏览器守卫仅改善导航体验；每个后端接口仍独立验证 Token、租户和权限。
router.beforeEach((to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.isAuthenticated) return '/login'
  if (to.path === '/login' && auth.isAuthenticated) return '/dashboard'
})

export default router
