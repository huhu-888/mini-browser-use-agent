import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import App from './App.vue'
import router from './router'
import { handleUnauthorized } from './stores/auth'
import { setUnauthorizedHandler } from './api/client'

// C1：任何业务请求收到 401（token 缺失/过期/无效）时：
// 1) 清理本地登录态并写入提示；2) 若当前不在登录页，带着 redirect 跳回登录页。
// 403（非项目成员/缺少项目权限）不会走到这里，由各页面直接展示 problem.detail/title。
setUnauthorizedHandler(() => {
  handleUnauthorized()
  const current = router.currentRoute.value
  if (current.name !== 'login') {
    void router.replace({ name: 'login', query: { redirect: current.fullPath } })
  }
})

createApp(App).use(router).use(ElementPlus).mount('#app')
