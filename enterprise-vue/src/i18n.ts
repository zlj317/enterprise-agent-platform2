/** 应用级国际化入口，共享基础文案与页面私有文案在此合并。 */
import { createI18n } from 'vue-i18n'
import { ref, watch } from 'vue'
import zhCN from '@shared/locales/zh-CN'
import en from '@shared/locales/en'
import { applyLocale, detectLocale, normalizeLocale, type AppLocale } from '@shared/locales'
import zhPages from './locales/zh-CN'
import enPages from './locales/en'
import zhElement from 'element-plus/es/locale/lang/zh-cn'
import enElement from 'element-plus/es/locale/lang/en'

/** 页面语言包允许逐步扩展；公共分区在此显式声明，避免对象属性访问失真。 */
type MessageBundle = {
  common?: Record<string, string>
  navigation?: Record<string, string>
  roles?: Record<string, string>
  status?: Record<string, string>
  errors?: Record<string, string>
  fields?: Record<string, string>
  [section: string]: unknown
}

/** 合并共享字典和当前控制台页面字典，避免页面 key 覆盖公共 key。 */
function mergeMessages(shared: MessageBundle, pages: MessageBundle): MessageBundle {
  return {
    ...shared,
    ...pages,
    common: { ...shared.common, ...pages.common },
    navigation: { ...shared.navigation, ...pages.navigation },
    roles: { ...shared.roles, ...pages.roles },
    status: { ...shared.status, ...pages.status },
    errors: { ...shared.errors, ...pages.errors },
    fields: { ...shared.fields, ...pages.fields }
  }
}

/** 创建全局唯一的 i18n 实例，默认采用浏览器语言并持久化用户选择。 */
const initialLocale = detectLocale()
/** 绑定中英文语言代码到 Element Plus 语言对象，随全局 locale ref 联动。 */
const elementLocales = { 'zh-CN': zhElement, en: enElement } as const
const elementLocale = ref(elementLocales[initialLocale])
const i18n = createI18n({
  legacy: false,
  locale: initialLocale,
  fallbackLocale: 'en',
  messages: {
    'zh-CN': mergeMessages(zhCN, zhPages),
    en: mergeMessages(en, enPages)
  },
  missingWarn: false,
  fallbackWarn: false
})

/** 将当前语言对应的品牌标题同步到浏览器标签页。 */
function syncDocumentTitle(): void {
  applyLocale(normalizeLocale(i18n.global.locale.value), i18n.global.t('app.title'))
}

/** 切换语言后同步 HTML 属性、本地存储和标题，确保刷新及新开页面保持选择。 */
export function setLocale(locale: AppLocale): void {
  const normalized = normalizeLocale(locale)
  i18n.global.locale.value = normalized
  elementLocale.value = elementLocales[normalized]
  syncDocumentTitle()
}

/** Element Plus 配置与全局 i18n 共用同一响应式语言状态。 */
i18n.global.locale.value = initialLocale

/** 外部直接修改全局 locale 时也同步标题，避免不同入口产生不一致状态。 */
watch(i18n.global.locale, syncDocumentTitle)

/** 应用启动时立即同步文档语言和本地化标题，避免首屏仍显示英文 HTML 元信息。 */
syncDocumentTitle()
export { elementLocale, i18n }
