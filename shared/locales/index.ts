/** 共享语言包入口：保持框架无关，两个前端各自创建 vue-i18n 实例。 */
import en from './en'
import zhCN from './zh-CN'

/** 当前平台支持的界面语言代码。 */
export type AppLocale = 'zh-CN' | 'en'

/** 返回两套语言共用的基础文案。 */
export const sharedMessages: Record<AppLocale, typeof zhCN> = {
  'zh-CN': zhCN,
  en
}

/** 根据浏览器偏好选择语言，中文环境默认中文，其余默认英文。 */
export function detectLocale(): AppLocale {
  const stored = localStorage.getItem('agent_locale')
  if (stored === 'zh-CN' || stored === 'en') return stored
  return navigator.language.toLowerCase().startsWith('zh') ? 'zh-CN' : 'en'
}

/** 平台文档标题随界面语言切换，两个控制台默认共享同一品牌。 */
const documentTitles: Record<AppLocale, string> = {
  'zh-CN': 'Enterprise Agent 平台',
  en: 'Enterprise Agent Platform'
}

/** 持久化语言并同步文档语言和标题，供跨页面及两个控制台共同使用。 */
export function applyLocale(locale: AppLocale, title = documentTitles[locale]): void {
  localStorage.setItem('agent_locale', locale)
  document.documentElement.lang = locale
  document.title = title
}

/** 将任意语言值规范为受支持代码，避免非法存储值破坏运行时。 */
export function normalizeLocale(value: unknown): AppLocale {
  return value === 'zh-CN' || value === 'en' ? value : 'en'
}
