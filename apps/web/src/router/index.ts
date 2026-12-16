import { createRouter, createWebHistory, type RouteLocationNormalized, type RouteRecordRaw } from 'vue-router'
import PagePlaceholder from '@/components/PagePlaceholder.vue'
import M3HomeView from '@/views/M3/HomeView.vue'
import M3TaskListView from '@/views/M3/TaskListView.vue'
import M3TaskCreateView from '@/views/M3/TaskCreateView.vue'
import M3TaskDetailView from '@/views/M3/TaskDetailView.vue'
import M3ApprovalView from '@/views/M3/ApprovalView.vue'
import M2LiveView from '@/views/M2/LiveView.vue'
import ReplayPage from '@/views/M4/ReplayPage.vue'
import EvaluationPage from '@/views/M6/EvaluationPage.vue'
import ProfilesPage from '@/views/M6/ProfilesPage.vue'
import LoginView from '@/views/LoginView.vue'
import {
  authState,
  hasValidAuthToken,
  logout,
  resolvePostLoginPath,
  restoreSession,
} from '@/stores/auth'

/**
 * 12 个页面路由一次建齐，与产品方案第 4 章模块边界一一对应。
 * meta.module 标注归属模块，meta.title 供占位页显示。
 * 认领后各自替换 component 为自己的实现，路由路径与 meta 不要改（避免契约漂移）。
 */
const routes: RouteRecordRaw[] = [
  { path: '/', name: 'home', component: M3HomeView, meta: { title: '首页', module: 'M3' } },
  { path: '/login', name: 'login', component: LoginView, meta: { title: '登录', module: 'M1' } },
  { path: '/tasks', name: 'tasks', component: M3TaskListView, meta: { title: '任务', module: 'M3' } },
  { path: '/tasks/new', name: 'task-create', component: M3TaskCreateView, meta: { title: '创建任务', module: 'M3' } },
  { path: '/tasks/:id', name: 'task-detail', component: M3TaskDetailView, meta: { title: '任务详情', module: 'M3' } },
  { path: '/tasks/:id/approval', name: 'approval', component: M3ApprovalView, meta: { title: '人工确认', module: 'M3' } },
  { path: '/tasks/:id/replay', name: 'replay', component: ReplayPage, meta: { title: '回放', module: 'M4' } },
  { path: '/browsers', name: 'browsers', component: M2LiveView, meta: { title: '浏览器', module: 'M2' } },
  { path: '/profiles', name: 'profiles', component: ProfilesPage, meta: { title: 'Profile', module: 'M6' } },
  { path: '/workflows', name: 'workflows', component: PagePlaceholder, props: { title: '工作流', owner: 'M5 工作流' }, meta: { title: '工作流', module: 'M5' } },
  { path: '/evaluation', name: 'evaluation', component: EvaluationPage, meta: { title: '评测', module: 'M6' } },
  { path: '/settings', name: 'settings', component: PagePlaceholder, props: { title: '项目设置', owner: 'M1 账户·项目·权限' }, meta: { title: '设置', module: 'M1' } },
]

/**
 * 路由守卫（C1 鉴权闭环）：
 *  - 除登录页外，没有有效 token 一律送去 /login，并把原目标放进 redirect；
 *  - 刷新后内存里只有持久化的 token 而尚无用户/项目信息（ready=false）时，
 *    先用 GET /auth/me 校验并拉取项目列表；校验失败由 restoreSession 清理登录态并留提示；
 *  - 已登录用户访问 /login：直接回到 redirect 目标或首页，避免重复登录；
 *  - 不拦截 401 全局回调里的跳转：回调先 handleUnauthorized() 清空 token，再 replace 到 /login。
 */
async function authGuard(to: RouteLocationNormalized) {
  const authed = hasValidAuthToken()

  if (to.name === 'login') {
    if (!authed) {
      // 过期 token 残留：清掉并提示，不跳转
      if (authState.token) {
        logout('登录已过期，请重新登录')
      }
      return true
    }
    if (!authState.ready) {
      const ok = await restoreSession()
      if (!ok) return true
    }
    return resolvePostLoginPath(to.query.redirect)
  }

  if (!authed) {
    if (authState.token) {
      logout('登录已过期，请重新登录')
    }
    return { name: 'login', query: { redirect: to.fullPath } }
  }

  if (!authState.ready) {
    const ok = await restoreSession()
    if (!ok) {
      return { name: 'login', query: { redirect: to.fullPath } }
    }
  }
  return true
}

const router = createRouter({
  history: createWebHistory(),
  routes,
})

router.beforeEach((to) => authGuard(to))

export default router

export { routes }
