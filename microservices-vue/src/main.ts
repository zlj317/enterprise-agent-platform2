import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import * as icons from '@element-plus/icons-vue'
import 'element-plus/dist/index.css'
// 业务页面的设计系统保持只读复用，微服务专属样式在下方独立追加。
import '@platform-ui/style.css'
import './style.css'
import App from './App.vue'
import router from './router'
import { i18n } from './i18n'

// 创建独立前端应用实例；不会与单体版共享运行时状态或构建产物。
const app = createApp(App)
app.use(createPinia())
app.use(router)
app.use(i18n)
app.use(ElementPlus)
// 全局注册图标，供复用页面与微服务拓扑页直接使用。
for (const [name, component] of Object.entries(icons)) {
  app.component(name, component)
}
app.mount('#app')
