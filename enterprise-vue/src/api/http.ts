// 基础地址为空时请求同源接口，由 Vite 或 Nginx 代理；独立部署可通过 VITE_API_BASE_URL 指定网关地址。
import { i18n } from '../i18n'
const baseUrl = (import.meta.env.VITE_API_BASE_URL || '').replace(/\/$/, '')
/** 动态错误 key 无法被静态推导；在 HTTP 边界收窄翻译函数类型，避免递归泛型实例化。 */
const translate = i18n.global.t as (key: string, fallback?: string) => string

/** 根据 HTTP 状态或后端稳定错误码生成本地化消息，原始 message 仅用于日志。 */
function translateError(status: number, payload: any): string {
  // 只接受字符串 messageKey，防止异常响应注入非文本键导致运行时解析失败。
  const explicit = typeof payload?.messageKey === 'string' ? payload.messageKey : ''
  const fallbackKey = typeof payload?.message === 'string' && payload.message.startsWith('errors.')
    ? payload.message
    : ''
  const key = explicit || `HTTP_${status}`
  // 未识别的业务错误回退到通用文案，不把服务端英文原文直接呈现给用户。
  return translate(`errors.${key}`, fallbackKey ? translate(fallbackKey) : translate('errors.UNKNOWN'))
}

/** 构造同时提供 message 和 localizedMessage 的错误，兼容现有页面的两种读取方式。 */
function localizedError(message: string, payload?: any): Error & { localizedMessage: string; errorCode?: string; messageKey?: string } {
  const error = new Error(message) as Error & { localizedMessage: string; errorCode?: string; messageKey?: string }
  error.localizedMessage = message
  if (typeof payload?.errorCode === 'string') error.errorCode = payload.errorCode
  if (typeof payload?.messageKey === 'string') error.messageKey = payload.messageKey
  return error
}

/** 读取认证状态仓库持久化的不透明 Bearer Token。 */
function authToken() {
  return localStorage.getItem('agent_token') || ''
}

/** 解析 JSON 或文本响应，统一 API 错误格式，并拆解标准响应中的 data 数据体。 */
async function parseResponse(response: Response) {
  // 先一次性读取文本，使空响应、JSON 响应和代理层纯文本错误共用同一解析流程。
  const text = await response.text()
  let payload: any = null
  if (text) {
    try {
      payload = JSON.parse(text)
    } catch {
      // 保留非 JSON 错误正文（例如 Nginx 502 页面），便于排查网关或服务故障。
      payload = text
    }
  }
  if (!response.ok) {
    const message = translateError(response.status, payload)
    if (response.status === 401) {
      // 收到 401 时清除本地会话并返回登录页；已经在登录页则避免重复跳转。
      localStorage.removeItem('agent_token')
      localStorage.removeItem('agent_user')
      if (!location.pathname.startsWith('/login')) location.assign('/login')
    }
    throw localizedError(message, payload)
  }
  if (payload && typeof payload === 'object' && 'code' in payload) {
    // HTTP 200 中的业务失败同样使用稳定错误 key，并保留机器可读错误码。
    if (payload.code !== 0) throw localizedError(translateError(400, payload), payload)
    return payload.data
  }
  return payload
}

/** 生成写入请求的幂等键，优先使用浏览器加密安全的 UUID 实现。 */
function idempotencyKey() {
  // 时间戳与随机数兜底用于兼容旧浏览器或不支持 randomUUID 的非安全本地上下文。
  return globalThis.crypto?.randomUUID?.() || `${Date.now()}-${Math.random().toString(16).slice(2)}`
}

/** 统一的 fetch 封装，处理认证、JSON、multipart 和显式幂等键请求。 */
export async function apiRequest(path: string, options: RequestInit = {}) {
  // 复制请求头，避免向调用方传入的 Headers 或普通对象写入认证信息。
  const headers = new Headers(options.headers)
  // 把界面语言发送给后端，使其在新增本地化错误契约后保持同一语言。
  headers.set('Accept-Language', i18n.global.locale.value)
  const token = authToken()
  if (token) headers.set('Authorization', `Bearer ${token}`)
  // multipart 边界由浏览器生成；仅普通对象或字符串请求体需要补充 JSON Content-Type。
  if (options.body && !(options.body instanceof FormData) && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }
  // 后端写入接口要求幂等键；调用方若进行真实重试，必须显式复用原请求的键。
  if (['POST', 'PUT', 'DELETE', 'PATCH'].includes((options.method || 'GET').toUpperCase()) && !headers.has('Idempotency-Key')) {
    headers.set('Idempotency-Key', idempotencyKey())
  }
  let response: Response
  try {
    response = await fetch(baseUrl + path, { ...options, headers })
  } catch {
    // 浏览器 fetch 对网络失败只暴露 TypeError，这里转换为稳定本地化错误。
    throw localizedError(translate('errors.NETWORK_ERROR'))
  }
  return parseResponse(response)
}

/** 面向页面的轻量 HTTP 动词封装；查询参数构造会忽略未定义、null 和空字符串。 */
export const api = {
  get: (path: string, params?: Record<string, any>) => {
    const query = new URLSearchParams()
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && value !== '') query.set(key, String(value))
    })
    return apiRequest(`${path}${query.size ? `?${query}` : ''}`)
  },
  post: (path: string, body?: any) => apiRequest(path, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body) }),
  put: (path: string, body?: any) => apiRequest(path, { method: 'PUT', body: body === undefined ? undefined : JSON.stringify(body) }),
  del: (path: string, params?: Record<string, any>) => {
    const query = new URLSearchParams()
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && value !== '') query.set(key, String(value))
    })
    return apiRequest(`${path}${query.size ? `?${query}` : ''}`, { method: 'DELETE' })
  },
  // FormData 原样传递，使文件与普通表单字段共享同一个 multipart 请求。
  upload: (path: string, formData: FormData) => apiRequest(path, { method: 'POST', body: formData })
}

/** 携带认证信息获取二进制响应，并通过临时对象 URL 触发浏览器下载。 */
export async function downloadFile(path: string, fileName: string) {
  const headers = new Headers()
  // 下载请求与普通 API 保持相同语言协商，便于网关返回可本地化的错误。
  headers.set('Accept-Language', i18n.global.locale.value)
  const token = authToken()
  if (token) headers.set('Authorization', `Bearer ${token}`)
  const response = await fetch(baseUrl + path, { headers })
  if (!response.ok) throw localizedError(translate('common.downloadFailed'))
  const blob = await response.blob()
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = fileName
  anchor.click()
  // 点击已排队导航后释放 Blob 地址，避免重复导出造成对象 URL 泄漏。
  URL.revokeObjectURL(url)
}
