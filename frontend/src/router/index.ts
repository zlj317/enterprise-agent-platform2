import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '../stores/auth'

// 页面组件按路由懒加载，使每个控制台工作区在生产构建中形成独立代码块。
const routes: RouteRecordRaw[] = [
  { path: '/login', component: () => import('../views/LoginView.vue'), meta: { public: true } },
  {
    path: '/',
    component: () => import('../layouts/AppShell.vue'),
    children: [
      { path: '', redirect: '/dashboard' },
      { path: 'dashboard', component: () => import('../views/DashboardView.vue') },
      { path: 'apps', component: () => import('../views/AgentAppsView.vue') },
      { path: 'chat', component: () => import('../views/ChatView.vue') },
      { path: 'knowledge', component: () => import('../views/KnowledgeView.vue') },
      { path: 'prompts', component: () => import('../views/PromptStudioView.vue') },
      { path: 'tools', component: () => import('../views/ToolsView.vue') },
      { path: 'models', component: () => import('../views/ModelsView.vue') },
      { path: 'memory', component: () => import('../views/MemoryView.vue') },
      { path: 'evaluations', component: () => import('../views/EvaluationView.vue') },
      { path: 'monitor', component: () => import('../views/MonitorView.vue') },
      { path: 'governance', component: () => import('../views/GovernanceView.vue') },
      { path: 'resources', component: () => import('../views/ResourcesView.vue') }
    ]
  },
  { path: '/:pathMatch(.*)*', redirect: '/dashboard' }
]

// History 路由模式需要 Nginx 或 Vite 回退到 index.html，以支持直接访问和刷新。
const router = createRouter({ history: createWebHistory(), routes })
/** 浏览器端导航守卫只控制页面跳转；API 授权仍由后端独立执行。 */
router.beforeEach((to) => {
  const auth = useAuthStore()
  // 未登录访问私有页面时跳转登录页；已登录用户则不再停留在登录页。
  if (!to.meta.public && !auth.isAuthenticated) return '/login'
  if (to.path === '/login' && auth.isAuthenticated) return '/dashboard'
})
export default router
