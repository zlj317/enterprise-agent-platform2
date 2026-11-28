import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import * as icons from '@element-plus/icons-vue'
import 'element-plus/dist/index.css'
import './style.css'
import App from './App.vue'
import router from './router'
import { i18n } from './i18n'

// 创建唯一的 Vue 应用根实例，并按顺序安装状态管理、路由和界面插件。
const app = createApp(App)
app.use(createPinia())
app.use(router)
app.use(i18n)
// Element Plus 在 App.vue 的 ConfigProvider 中读取响应式语言对象。
app.use(ElementPlus)
// 全局注册图标，使模板可直接使用 <ElIconName />，无需在各页面重复导入。
for (const [name, component] of Object.entries(icons)) {
  app.component(name, component)
}
// 用渲染后的控制台替换 index.html 中的静态 #app 节点。
app.mount('#app')
