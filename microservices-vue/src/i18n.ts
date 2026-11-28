import { i18n, elementLocale, setLocale } from '@platform-ui/i18n'
import zhMicro from './locales/zh-CN'
import enMicro from './locales/en'

// 微服务专属文案合并到同一实例，保证复用页面、HTTP 错误和拓扑页同时切换语言。
i18n.global.mergeLocaleMessage('zh-CN', zhMicro)
i18n.global.mergeLocaleMessage('en', enMicro)

export { i18n, elementLocale, setLocale }
