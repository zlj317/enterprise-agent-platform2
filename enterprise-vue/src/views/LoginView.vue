<template>
  <!-- 公开登录页面；凭据始终由后端校验，不在浏览器本地验证。 -->
  <div class="login-page">
    <section class="login-story">
      <div class="login-brand">
        <div class="brand-mark"><el-icon :size="22"><Cpu /></el-icon></div>
        {{ t('app.title') }}
      </div>
      <div>
        <!-- 标题分段插值并保留强调样式，避免把 HTML 放进国际化消息。 -->
        <h1 class="login-headline">{{ t('login.headlinePrefix') }}<em>{{ t('login.headlineEmphasis') }}</em></h1>
        <p class="login-copy">{{ t('login.copy') }}</p>
      </div>
      <div class="login-features">
        <span><el-icon><CircleCheck /></el-icon> {{ t('login.tenantIsolation') }}</span>
        <span><el-icon><CircleCheck /></el-icon> {{ t('login.auditChain') }}</span>
        <span><el-icon><CircleCheck /></el-icon> {{ t('login.governance') }}</span>
      </div>
    </section>

    <section class="login-panel">
      <div class="login-card">
        <h2>{{ t('login.welcome') }}</h2>
        <p>{{ t('login.signInCopy') }}</p>
        <!-- 阻止表单原生提交，使按 Enter 与点击按钮走同一异步登录流程。 -->
        <el-form label-position="top" :model="form" :rules="rules" @submit.prevent="submit">
          <el-form-item :label="t('login.tenantId')" prop="tenantId">
            <el-input-number v-model="form.tenantId" :min="1" style="width: 100%" />
          </el-form-item>
          <el-form-item :label="t('login.username')" prop="username">
            <el-input v-model="form.username" size="large" :placeholder="t('login.usernamePlaceholder')" :prefix-icon="User" />
          </el-form-item>
          <el-form-item :label="t('login.password')" prop="password">
            <el-input v-model="form.password" size="large" type="password" show-password :placeholder="t('login.passwordPlaceholder')" :prefix-icon="Lock" @keyup.enter="submit" />
          </el-form-item>
          <el-button class="login-submit" type="primary" size="large" :loading="loading" @click="submit">{{ t('login.signIn') }}</el-button>
        </el-form>

        <!-- 登录页同样提供即时语言切换，未登录用户也能选择熟悉语言。 -->
        <div class="login-language"><LocaleSwitch /></div>
        <!-- 内置凭据仅用于演示，生产环境绝不能初始化这些账户。 -->
        <div class="demo-accounts">
          <div class="muted" style="font-size: 11px; margin-bottom: 8px">{{ t('login.demoAccounts') }}</div>
          <div v-for="account in accounts" :key="account.username" class="demo-account" @click="fill(account)">
            <span><strong>{{ account.label }}</strong> · {{ account.username }}</span>
            <span class="mono">{{ account.password }}</span>
          </div>
        </div>

        <!-- 演示 SSO 将固定代码映射到用户，不是生产 OIDC 联邦认证。 -->
        <div class="mt-24">
          <div class="muted" style="font-size: 11px; margin-bottom: 10px">{{ t('login.demoSSO') }}</div>
          <div class="flex gap-8" style="flex-wrap: wrap">
            <el-button size="small" @click="sso('railway-admin')">{{ t('login.administrator') }}</el-button>
            <el-button size="small" @click="sso('railway-teacher')">{{ t('login.instructor') }}</el-button>
            <el-button size="small" @click="sso('railway-student')">{{ t('login.student') }}</el-button>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
/** 密码与演示 SSO 登录入口，认证结果统一写入共享认证状态仓库。 */
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { CircleCheck, Lock, User } from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'
import { useI18n } from 'vue-i18n'
import LocaleSwitch from '../components/LocaleSwitch.vue'

// 状态仓库持久化服务端返回的不透明 Token；仅登录成功后才执行路由跳转。
const auth = useAuthStore()
const router = useRouter()
const { t } = useI18n()
// 密码和 SSO 请求共用一个加载标志，避免用户同时提交两种登录方式。
const loading = ref(false)
// 默认填入内置演示租户和账户，便于首次启动直接体验。
const form = reactive({ tenantId: 1001, username: 'admin', password: 'Admin@123' })
const rules = computed(() => ({
  username: [{ required: true, message: t('common.required'), trigger: 'blur' }],
  password: [{ required: true, message: t('common.required'), trigger: 'blur' }]
}))
// 演示身份覆盖管理员、教师、学员和只读审计员角色。
const accounts = computed(() => [
  { label: t('login.administrator'), username: 'admin', password: 'Admin@123' },
  { label: t('login.instructor'), username: 'teacher', password: 'Teacher@123' },
  { label: t('login.student'), username: 'student', password: 'Student@123' },
  { label: t('login.auditor'), username: 'auditor', password: 'Audit@123' }
])

/** 将演示身份复制到表单，但不自动提交登录。 */
function fill(account: any) {
  form.username = account.username
  form.password = account.password
}
/** 使用租户、用户名和密码认证，成功后进入控制台。 */
async function submit() {
  loading.value = true
  try {
    await auth.login({ ...form })
    ElMessage.success(t('common.signedIn'))
    router.push('/dashboard')
  } catch (error: any) {
    ElMessage.error(error.localizedMessage || error.message)
  } finally {
    loading.value = false
  }
}
/** 使用固定演示 SSO 代码兑换与密码登录相同的不透明会话。 */
async function sso(code: string) {
  loading.value = true
  try {
    await auth.sso(code, form.tenantId)
    router.push('/dashboard')
  } catch (error: any) {
    ElMessage.error(error.localizedMessage || error.message)
  } finally {
    loading.value = false
  }
}
</script>
