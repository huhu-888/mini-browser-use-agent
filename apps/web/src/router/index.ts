import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { forwardTaskGoal } from '@/views/M3/createFlow'
import M2SessionsPage from '@/views/M2/SessionsPage.vue'
import M4ReplayPage from '@/views/M4/ReplayPage.vue'
import EvaluationPage from '@/views/M6/EvaluationPage.vue'
import ProfilesPage from '@/views/M6/ProfilesPage.vue'
import ProfileLoginPage from '@/views/M6/ProfileLoginPage.vue'
import LoginView from '@/views/M1/LoginView.vue'
import SettingsView from '@/views/M1/SettingsView.vue'
import WorkflowListView from '@/views/M5/WorkflowListView.vue'
import WorkflowEditView from '@/views/M5/WorkflowEditView.vue'
import WorkflowDetailView from '@/views/M5/WorkflowDetailView.vue'
import { getToken } from '@/api/session'
import { installUnauthorizedRecovery } from '@/api/authRecovery'

// 详情、审批等页面按路由加载，登录和列表无需下载整套监控组件。
const M3HomeView = () => import('@/views/M3/HomeView.vue')
const M3TaskListView = () => import('@/views/M3/TaskListView.vue')
const M3TaskCreateView = () => import('@/views/M3/TaskCreateView.vue')
const M3TaskDetailView = () => import('@/views/M3/TaskDetailView.vue')
const M3ApprovalView = () => import('@/views/M3/ApprovalView.vue')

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
  { path: '/tasks/:id/replay', name: 'replay', component: M4ReplayPage, meta: { title: '回放', module: 'M4' } },
  { path: '/browsers', name: 'browsers', component: M2SessionsPage, meta: { title: '浏览器', module: 'M2' } },
  { path: '/profiles', name: 'profiles', component: ProfilesPage, meta: { title: 'Profile', module: 'M6' } },
  {
    path: '/profiles/:profileId/login',
    name: 'profile-login',
    component: ProfileLoginPage,
    meta: { title: 'Profile 登录', module: 'M6' },
  },
  // ---- M5 工作流：列表 / 新建 / 编辑 / 详情（运行 + 历史） ----
  { path: '/workflows', name: 'workflows', component: WorkflowListView, meta: { title: '工作流', module: 'M5' } },
  { path: '/workflows/new', name: 'workflow-new', component: WorkflowEditView, meta: { title: '新建工作流', module: 'M5' } },
  { path: '/workflows/:id/edit', name: 'workflow-edit', component: WorkflowEditView, meta: { title: '编辑工作流', module: 'M5' } },
  { path: '/workflows/:id', name: 'workflow-detail', component: WorkflowDetailView, meta: { title: '运行工作流', module: 'M5' } },
  { path: '/evaluation', name: 'evaluation', component: EvaluationPage, meta: { title: '评测', module: 'M6' } },
  { path: '/settings', name: 'settings', component: SettingsView, meta: { title: '设置', module: 'M1' } },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
})

router.beforeEach(forwardTaskGoal)

// 接口层（apps/web/src/api/m3/http.ts）收到 401 时通过这里回到登录页并带上原地址回跳。
// 反向注册而不是在 api 层 import router，避免 router → views → api → router 的循环依赖。
installUnauthorizedRecovery({
  getCurrentPath: () => router.currentRoute.value.fullPath,
  navigateToLogin: (redirect) =>
    router.replace(redirect ? { path: '/login', query: { redirect } } : { path: '/login' }),
})

/**
 * 未登录只能停在 /login，其余页面一律要求先登录。
 *
 * 只做单向拦截：已登录访问 /login 时不跳转。因为登录页 onMounted 会清空本地会话，
 * 这正是 token 失效后重新登录、或换账号的入口；若在这里跳走，过期用户会被反复弹回，
 * 永远进不了登录页。
 *
 * 守卫只能判断"有没有 token"，判断不了"是否过期"；过期由接口 401 兜底，
 * 页面收到 401 后清会话再跳回登录。
 */
const PUBLIC_PATHS = new Set(['/login'])

router.beforeEach((to) => {
  const loggedIn = Boolean(getToken())

  if (!loggedIn && !PUBLIC_PATHS.has(to.path)) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }

  return true
})

export default router

export { routes }
