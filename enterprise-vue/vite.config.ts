import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

export default defineConfig(({ mode }) => {
  // 开发代理只读取 BACKEND_ 前缀变量；VITE_ 前缀变量由 Vite 自身处理。
  const backendUrl = loadEnv(mode, '.', 'BACKEND_').BACKEND_URL || 'http://127.0.0.1:8080'

  return {
    // 共享语言包位于前端目录之外，显式允许 Vite 读取，避免独立工程相互依赖。
    resolve: { alias: { '@shared': fileURLToPath(new URL('../shared', import.meta.url)) } },
    plugins: [vue()],
    // 开发服务器将 API 和文件请求代理到 Java，使本地模式始终使用同一浏览器源。
    server: {
      port: 5173,
      proxy: {
        '/api': backendUrl,
        '/files': backendUrl
      }
    },
    // 面向现代浏览器构建，并适当放宽控制台公共依赖代码块的体积告警阈值。
    build: {
      target: 'es2022',
      chunkSizeWarningLimit: 1200
    }
  }
})
