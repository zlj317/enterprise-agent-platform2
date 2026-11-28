import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

export default defineConfig(({ mode }) => {
  // 微服务前端只代理到独立网关；BACKEND_URL 保留为兼容别名，推荐使用 GATEWAY_URL。
  const env = loadEnv(mode, '.', '')
  const gatewayUrl = env.GATEWAY_URL || env.BACKEND_URL || 'http://127.0.0.1:18080'

  return {
    resolve: {
      alias: {
        '@shared': fileURLToPath(new URL('../shared', import.meta.url)),
        '@platform-ui': fileURLToPath(new URL('../enterprise-vue/src', import.meta.url))
      }
    },
    plugins: [vue()],
    server: {
      // 单体版默认使用 5173，微服务版固定使用 5174，避免两个 Vite 进程抢占端口。
      port: 5174,
      strictPort: true,
      fs: { allow: [fileURLToPath(new URL('..', import.meta.url))] },
      proxy: {
        '/api': gatewayUrl,
        '/files': gatewayUrl
      }
    },
    build: {
      target: 'es2022',
      chunkSizeWarningLimit: 1200
    }
  }
})
