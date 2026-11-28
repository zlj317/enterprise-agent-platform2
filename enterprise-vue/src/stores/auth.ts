import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { api } from '../api/http'

// 启动时恢复缓存用户；服务端仍会在每次请求中重新校验 Bearer Token。
const storedUser = localStorage.getItem('agent_user')
/** Pinia 认证状态仓库，维护浏览器会话并提供仅用于界面显示的权限便捷方法。 */
export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem('agent_token') || '')
  const user = ref<any>(storedUser ? JSON.parse(storedUser) : null)
  const isAuthenticated = computed(() => Boolean(token.value && user.value))
  // 超级管理员通配符只控制界面显示；后端 PermissionService 才是最终授权边界。
  const isSuperAdmin = computed(() => String(user.value?.roleCodes || '').includes('SUPER_ADMIN'))

  /** 判断菜单或按钮是否显示；任何 API 操作都不能仅依赖此前端判断进行保护。 */
  function hasPermission(code: string) {
    return isSuperAdmin.value || Boolean(user.value?.permissions?.includes(code))
  }

  /** 使用租户、用户名和密码登录，并持久化服务端返回的不透明会话。 */
  async function login(payload: { username: string; password: string; tenantId?: number; tenantCode?: string }) {
    const data = await api.post('/api/v1/auth/login', payload)
    token.value = data.token
    user.value = data.user
    localStorage.setItem('agent_token', data.token)
    localStorage.setItem('agent_user', JSON.stringify(data.user))
    return data
  }

  /** 兑换演示用 SSO 代码；当前实现不包含生产环境 OIDC 授权码重定向流程。 */
  async function sso(code: string, tenantId = 1001) {
    const data = await api.post('/api/v1/auth/sso', { code, tenantId })
    token.value = data.token
    user.value = data.user
    localStorage.setItem('agent_token', data.token)
    localStorage.setItem('agent_user', JSON.stringify(data.user))
    return data
  }

  /** 立即清除浏览器会话；基线实现不会调用服务端接口吊销 Token。 */
  function logout() {
    token.value = ''
    user.value = null
    localStorage.removeItem('agent_token')
    localStorage.removeItem('agent_user')
  }

  return { token, user, isAuthenticated, isSuperAdmin, hasPermission, login, sso, logout }
})
