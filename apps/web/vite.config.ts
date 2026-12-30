import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
      // 共享契约类型：packages/contracts/src 为唯一真源生成物
      '@contracts': fileURLToPath(new URL('../../packages/contracts/src', import.meta.url)),
    },
  },
  server: {
    // 通过内网穿透/反向代理访问时，Vite 会校验 Host 头并 403。
    // 这里放开仅用于本地演示与可用性测试；只影响 dev server，不影响 build 产物。
    allowedHosts: true,
    proxy: {
      '/api': {
        target: process.env.VITE_API_TARGET || 'http://localhost:8080',
        changeOrigin: true,
      },
      '/ws': {
        target: process.env.VITE_WS_TARGET || 'ws://localhost:8080',
        ws: true,
      },
    },
  },
})
