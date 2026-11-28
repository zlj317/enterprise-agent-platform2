<template>
  <!--
    受治理的培训助手。消息以文本或 Markdown 渲染，不直接执行模型返回的 HTML；
    所有会话和运行写入操作仍由后端执行授权校验。
  -->
  <div>
    <PageHeader :title="t('chat.title')" :subtitle="t('chat.subtitle')">
      <template #actions>
        <el-tag effect="plain" type="success"><el-icon><CircleCheck /></el-icon>&nbsp; {{ t('chat.safetyActive') }}</el-tag>
        <el-button :icon="Refresh" @click="loadSessions">{{ t('common.refresh') }}</el-button>
      </template>
    </PageHeader>

    <div class="chat-layout">
      <!-- 会话在服务端按租户隔离；切换会话不会暴露其他租户的数据。 -->
      <aside class="session-panel">
        <div class="session-head">
          <div class="flex-between">
            <strong>{{ t('chat.conversations') }}</strong>
            <el-button type="primary" link :icon="Plus" @click="newSession">{{ t('chat.newSession') }}</el-button>
          </div>
          <el-select v-model="selectedAppId" class="full-width mt-16" :placeholder="t('chat.allApplications')" clearable @change="loadSessions">
            <el-option v-for="app in apps" :key="app.app_id" :label="app.app_name" :value="app.app_id" />
          </el-select>
        </div>
        <!-- ID 按字符串比较，避免 Snowflake ID 跨 JSON 边界时丢失精度。 -->
        <div v-loading="sessionsLoading" class="session-list">
          <div v-for="session in sessions" :key="session.session_id" class="session-item" :class="{ active: String(session.session_id) === String(activeSessionId) }" @click="selectSession(session)">
            <div class="flex-between gap-8">
              <span class="session-title">{{ session.title || session.session_code }}</span>
              <!-- 阻止事件冒泡，避免删除会话时同时触发会话选中。 -->
              <el-icon class="session-delete" @click.stop="removeSession(session)"><Delete /></el-icon>
            </div>
            <div class="session-meta">{{ appName(session.app_id) }} · {{ t('chat.messages', { count: session.msg_count || 0 }) }}</div>
            <div class="session-meta">{{ formatTime(session.last_active_time || session.update_time) }}</div>
          </div>
          <div v-if="!sessions.length && !sessionsLoading" class="empty-state">{{ t('chat.noConversations') }}</div>
        </div>
      </aside>

      <section class="chat-panel">
        <div class="chat-head">
          <div class="flex gap-12" style="align-items:center">
            <el-avatar :size="36" style="background:#eeeeff;color:#5b5bd6"><el-icon><ChatDotRound /></el-icon></el-avatar>
            <div>
              <strong>{{ activeApp?.app_name || t('chat.defaultApp') }}</strong>
              <div class="muted" style="font-size:11px">{{ activeApp?.description || t('chat.selectAppCopy') }}</div>
            </div>
          </div>
          <div class="flex gap-8">
            <el-select v-model="selectedAppId" style="width:190px" :placeholder="t('chat.application')" @change="changeApp">
              <el-option v-for="app in apps" :key="app.app_id" :label="app.app_name" :value="app.app_id" />
            </el-select>
            <el-button v-if="activeSessionId" text type="primary" @click="exportConversation">{{ t('chat.export') }}</el-button>
          </div>
        </div>

        <!-- 消息容器引用仅用于将最新流式阶段滚动到可视区域。 -->
        <div ref="messageContainer" class="chat-messages">
          <div v-if="!messages.length" class="chat-welcome">
            <div class="welcome-orb"><el-icon :size="34"><Cpu /></el-icon></div>
            <h2>{{ t('chat.welcome') }}</h2>
            <p>{{ t('chat.welcomeCopy') }}</p>
            <div class="welcome-grid">
              <button v-for="prompt in promptSuggestions" :key="prompt.key" @click="question = prompt.text">
                <el-icon><component :is="prompt.icon" /></el-icon>
                <strong>{{ prompt.title }}</strong>
                <span>{{ prompt.description }}</span>
              </button>
            </div>
          </div>
          <div v-for="message in messages" :key="message.localId || message.msg_id" class="message-row" :class="message.role === 'USER' ? 'user' : 'assistant'">
            <div class="message-avatar"><el-icon v-if="message.role !== 'USER'"><Cpu /></el-icon><span v-else>{{ t('chat.me') }}</span></div>
            <div class="message-body">
              <!-- MarkdownIt 配置 html:false，模型输出不能注入任意 HTML。 -->
              <div class="message-bubble" v-html="renderMarkdown(message.content)"></div>
              <div v-if="message.citations?.length" class="citation-list">
                <span v-for="citation in parseCitations(message.citations)" :key="citation.index" class="citation-chip" :title="citation.snippet">
                  [{{ citation.index }}] {{ citation.document }} · p.{{ citation.page }}
                </span>
              </div>
              <!-- 阶段文案只是临时界面反馈，不代表逐 Token 模型流式输出。 -->
              <div v-if="message.stageKey" class="message-stage"><el-icon class="is-loading"><Loading /></el-icon>{{ stageText(message) }}</div>
              <div v-if="message.role !== 'USER' && message.msg_id && !streaming" class="message-actions">
                <el-button link size="small" :type="message.feedback === 1 ? 'success' : 'default'" @click="feedback(message, 1)"><el-icon><Select /></el-icon> {{ t('chat.helpful') }}</el-button>
                <el-button link size="small" :type="message.feedback === -1 ? 'danger' : 'default'" @click="feedback(message, -1)"><el-icon><Close /></el-icon> {{ t('chat.needsWork') }}</el-button>
              </div>
            </div>
          </div>
        </div>

        <div class="chat-composer">
          <div class="quick-prompts">
            <el-tag v-for="prompt in promptSuggestions.slice(0, 3)" :key="prompt.key" effect="plain" @click="question = prompt.text">{{ prompt.title }}</el-tag>
          </div>
          <!-- 运行期间禁用输入，避免用户误发起重叠请求。 -->
          <div class="composer-box">
            <el-input v-model="question" type="textarea" :rows="2" resize="none" :disabled="streaming" :placeholder="t('chat.placeholder')" @keydown.ctrl.enter="send" />
            <el-button v-if="streaming" type="danger" plain @click="stopStream">{{ t('chat.stop') }}</el-button>
            <el-button v-else type="primary" :icon="Promotion" :disabled="!question.trim() || !selectedAppId" @click="send">{{ t('chat.send') }}</el-button>
          </div>
          <div class="composer-hint">{{ t('chat.composerHint') }}</div>
        </div>
      </section>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * Agent 会话与基于阶段事件的 SSE 浏览器客户端。
 *
 * 后端当前发送检索、工具、模型和回答等生命周期阶段，而不是 Token 增量。
 * 客户端尚未实现 Last-Event-ID 回放或 Redis Streams 恢复；网络中断后需重新发起运行。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ChatDotRound, CircleCheck, Close, Cpu, Delete, Loading, Plus, Promotion, Refresh, Select } from '@element-plus/icons-vue'
import MarkdownIt from 'markdown-it'
import { useI18n } from 'vue-i18n'
import { api } from '../api/http'
import PageHeader from '../components/PageHeader.vue'

// 组合式翻译提供响应式语言状态，日期与动态阶段在切换后立即刷新。
const { t, locale } = useI18n()

// 管理 API 由资源 Schema 驱动，因此动态返回记录刻意保持宽松类型。
const apps = ref<any[]>([])
const sessions = ref<any[]>([])
// 用户与助手消息先以乐观行展示，运行完成后再用数据库持久化记录替换。
const messages = ref<any[]>([])
// 打开会话前，输入区所选应用可以与当前活动会话所属应用不同。
const selectedAppId = ref<any>()
const activeSessionId = ref<any>()
const question = ref('')
// 流式运行期间锁定输入区并隐藏消息反馈按钮，直到本次运行结束。
const streaming = ref(false)
const sessionsLoading = ref(false)
const messageContainer = ref<HTMLElement>()
// AbortController 只取消浏览器读取；后端执行、配额记账和审计仍可能继续。
let streamController: AbortController | null = null
// html:false 阻断原始 HTML；换行与链接识别只改善可读性，不削弱该安全边界。
const markdown = new MarkdownIt({ html: false, breaks: true, linkify: true })
const activeApp = computed(() => apps.value.find(app => String(app.app_id) === String(selectedAppId.value)))
// 预置铁路领域示例问题使用翻译 key；点击后成为用户输入，不再随语言自动重翻译。
const promptSuggestions = computed(() => {
  const suggestions = [
    { key: 'pantograph', icon: 'Aim' },
    { key: 'pto', icon: 'Tools' },
    { key: 'brake', icon: 'SetUp' }
  ]
  return suggestions.map(item => {
    const copy = t(`chat.suggestions.${item.key}`) as unknown as { title: string; description: string; text: string }
    return { ...item, ...copy }
  })
})

/** 渲染模型 Markdown，并将数字引用标记 [1] 转换为上标。 */
function renderMarkdown(content: string) {
  return markdown.render(String(content || '').replace(/\[(\d+)\]/g, '<sup>[$1]</sup>'))
}
/** 兼容已解析的引用数组和持久化层返回的 JSON 文本。 */
function parseCitations(raw: any) {
  if (Array.isArray(raw)) return raw
  if (!raw) return []
  try { return JSON.parse(raw) } catch { return [] }
}
/** 将 SQL 风格时间戳转换为浏览器本地时间，不修改原始值。 */
function formatTime(value: any) {
  if (!value) return '—'
  return new Date(String(value).replace(' ', 'T')).toLocaleString(locale.value === 'zh-CN' ? 'zh-CN' : 'en-US', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' })
}
/** 解析应用友好名称；历史应用已删除时仍显示本地化的 ID 兜底文案。 */
function appName(id: any) {
  return apps.value.find(app => String(app.app_id) === String(id))?.app_name || t('apps.modelFallback', { id })
}
/** 将临时阶段 key 与工具参数组合为当前语言文案。 */
function stageText(message: any) {
  return t(message.stageKey, { tool: message.stageTool || '' })
}
/** 加载已启用应用，并默认选择首个应用作为输入区目标。 */
async function loadApps() {
  const result = await api.get('/api/v1/resources/apps', { page: 1, size: 200 })
  apps.value = (result.records || []).filter((app: any) => app.status === 1)
  if (!selectedAppId.value && apps.value.length) selectedAppId.value = apps.value[0].app_id
}
/** 重新加载所选应用的会话；清空选择时加载当前可见的全部会话。 */
async function loadSessions() {
  sessionsLoading.value = true
  try {
    sessions.value = await api.get('/api/v1/agent/sessions', selectedAppId.value ? { appId: selectedAppId.value } : undefined)
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) } finally { sessionsLoading.value = false }
}
/** 打开已持久化历史；正在消费流式响应时禁止切换会话。 */
async function selectSession(session: any) {
  if (streaming.value) return
  activeSessionId.value = session.session_id
  selectedAppId.value = session.app_id
  const result = await api.get(`/api/v1/agent/sessions/${session.session_id}/messages`)
  messages.value = result.map((message: any) => ({ ...message, localId: message.msg_id }))
  await scrollMessages()
}
/** 在服务端创建空会话，使首条消息可以复用该会话 ID。 */
async function newSession() {
  if (!selectedAppId.value) return ElMessage.warning(t('chat.selectFirst'))
  try {
    const session = await api.post('/api/v1/agent/sessions', { appId: selectedAppId.value, title: t('chat.defaultSessionTitle') })
    activeSessionId.value = session.session_id
    messages.value = []
    question.value = ''
    await loadSessions()
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 切换应用前清空旧应用消息，再加载新应用会话。 */
function changeApp() {
  activeSessionId.value = undefined
  messages.value = []
  loadSessions()
}
/** 确认删除会话历史；若删除的是当前会话，同时清空消息画布。 */
async function removeSession(session: any) {
  try {
    await ElMessageBox.confirm(t('chat.deleteConfirm'), t('common.confirmDelete'), { type: 'warning' })
    await api.del(`/api/v1/agent/sessions/${session.session_id}`)
    if (String(activeSessionId.value) === String(session.session_id)) { activeSessionId.value = undefined; messages.value = [] }
    await loadSessions()
  } catch (error: any) { if (error !== 'cancel') ElMessage.error(error.localizedMessage || error.message) }
}
/**
 * 提交一次受治理运行，并持续消费 SSE 帧直至完成。
 *
 * 乐观消息行用于立即反馈；结束后重新加载持久化记录，以数据库生成的 ID、
 * 引用和反馈字段替换临时值。
 */
async function send() {
  // 拦截空输入、未选择应用和重复提交，避免无效或重叠运行。
  const text = question.value.trim()
  if (!text || !selectedAppId.value || streaming.value) return
  streaming.value = true
  question.value = ''
  // 服务端返回消息 ID 前，以本地 ID 保持 Vue 列表键稳定。
  const userMessage = { localId: `user-${Date.now()}`, role: 'USER', content: text }
  const assistantMessage = { localId: `assistant-${Date.now()}`, role: 'ASSISTANT', content: '', citations: [], stageKey: 'chat.stages.creating' }
  messages.value.push(userMessage, assistantMessage)
  await scrollMessages()
  // 通用 JSON 封装不暴露原始流，因此在此单独读取 Token。
  streamController = new AbortController()
  const token = localStorage.getItem('agent_token') || ''
  // 同源部署使用空基础地址；跨域部署可通过环境变量指定其他主机。
  const baseUrl = (import.meta.env.VITE_API_BASE_URL || '').replace(/\/$/, '')
  try {
    // 会话延迟创建，仅浏览页面的用户不会产生空会话记录。
    if (!activeSessionId.value) {
      const session = await api.post('/api/v1/agent/sessions', { appId: selectedAppId.value, title: text.slice(0, 60) })
      activeSessionId.value = session.session_id
      await loadSessions()
    }
    // EventSource 不能发送 Authorization 请求头，因此改用 fetch 读取响应流。
    const response = await fetch(`${baseUrl}/api/v1/agent/runs/stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}`, 'Accept-Language': locale.value },
      body: JSON.stringify({ appId: selectedAppId.value, sessionId: activeSessionId.value, question: text }),
      signal: streamController.signal
    })
    // HTTP 错误发生在 SSE 分帧之前，按 JSON 或纯文本解析即可。
    if (!response.ok || !response.body) {
      const errorText = await response.text()
      let payload: any = null
      try { payload = JSON.parse(errorText) } catch { /* 非 JSON 错误保留纯文本 */ }
      // SSE 前置错误沿用稳定 messageKey/errorCode，未识别时回退到 HTTP 状态文案。
      const errorKey = typeof payload?.messageKey === 'string' ? payload.messageKey : typeof payload?.errorCode === 'string' ? payload.errorCode : `HTTP_${response.status}`
      throw new Error(t(`errors.${errorKey}`, t('chat.requestFailed')))
    }
    // 网络分块可能切断 UTF-8 字符或 SSE 帧，因此保留解码器和缓冲区的连续状态。
    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      // 追加解码内容，只处理以空行分隔的完整帧，并保留末尾不完整数据。
      buffer += decoder.decode(value, { stream: true })
      const frames = buffer.split('\n\n')
      buffer = frames.pop() || ''
      for (const frame of frames) handleEvent(frame, assistantMessage)
    }
    // 兼容服务端未发送末尾空行直接关闭连接的情况，最后再解析一次残留帧。
    if (buffer.trim()) handleEvent(buffer, assistantMessage)
    const saved = await api.get(`/api/v1/agent/sessions/${activeSessionId.value}/messages`)
    messages.value = saved.map((message: any) => ({ ...message, localId: message.msg_id }))
    await loadSessions()
  } catch (error: any) {
    // Abort 表示用户主动停止；其他异常仍需展示给用户。
    if (error.name === 'AbortError') assistantMessage.stageKey = 'chat.stopped'
    else {
      assistantMessage.content = assistantMessage.content || t('chat.requestFailedWith', { message: error.localizedMessage || error.message })
      assistantMessage.stageKey = ''
      ElMessage.error(error.localizedMessage || error.message)
    }
  } finally {
    streaming.value = false
    streamController = null
    await scrollMessages()
  }
}
/** 解析单个 SSE 帧，并将后端生命周期事件映射到乐观助手消息行。 */
function handleEvent(frame: string, target: any) {
  let event = 'message'
  let data = ''
  // 忽略注释和 id 字段；基线协议只需处理 event 与 data 行。
  frame.split('\n').forEach(line => {
    if (line.startsWith('event:')) event = line.slice(6).trim()
    if (line.startsWith('data:')) data += line.slice(5).trim()
  })
  // 心跳帧或畸形的空帧没有可执行载荷，直接跳过。
  if (!data) return
  let payload: any
  try { payload = JSON.parse(data) } catch { payload = { message: data } }
  // 阶段标签用于解释后端进度；浏览器不伪造任何 Token 增量。
  const stages: Record<string, string> = {
    input_accepted: 'chat.stages.input_accepted',
    retrieval_completed: 'chat.stages.retrieval_completed',
    tool_started: 'chat.stages.tool_started',
    model_started: 'chat.stages.model_started'
  }
  if (event === 'answer') { target.content = payload.answer; target.citations = payload.citations; target.stageKey = '' }
  else if (event === 'done') { target.stageKey = ''; target.runId = payload.runId }
  else if (event === 'error') { target.content = t('chat.eventFailed', { message: payload.message }); target.stageKey = '' }
  else { target.stageKey = stages[event] || target.stageKey; target.stageTool = payload.tool }
}
/** 停止浏览器本地读取；后端仍可能继续持久化、配额记账和审计。 */
function stopStream() { streamController?.abort() }
/** 仅在服务端确认更新成功后，保存有用或需改进的反馈。 */
async function feedback(message: any, value: number) {
  try {
    await api.put(`/api/v1/agent/messages/${message.msg_id}/feedback`, { feedback: value })
    message.feedback = value
    ElMessage.success(t('chat.feedbackSaved'))
  } catch (error: any) { ElMessage.error(error.localizedMessage || error.message) }
}
/** 将当前展示的会话导出为本地 Markdown 文件。 */
function exportConversation() {
  const content = messages.value.map(message => `${message.role === 'USER' ? t('chat.me') : t('chat.defaultApp')}:\n${message.content}`).join('\n\n---\n\n')
  // 使用对象 URL 避免服务端往返；触发下载后立即释放地址。
  const url = URL.createObjectURL(new Blob([content], { type: 'text/markdown' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `conversation-${activeSessionId.value}.md`
  link.click()
  URL.revokeObjectURL(url)
}
/** 等待 Vue 完成新消息渲染后，再滚动到最新消息。 */
async function scrollMessages() {
  await nextTick()
  if (messageContainer.value) messageContainer.value.scrollTop = messageContainer.value.scrollHeight
}
// 先加载应用，因为会话筛选依赖当前所选应用。
onMounted(async () => { await loadApps(); await loadSessions() })
// 离开页面时中止未完成的浏览器读取，避免更新已卸载组件。
onBeforeUnmount(() => streamController?.abort())
</script>
