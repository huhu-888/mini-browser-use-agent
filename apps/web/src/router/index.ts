import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import PagePlaceholder from '@/components/PagePlaceholder.vue'
import M2LiveView from '@/views/M2/LiveView.vue'
import M4ReplayPage from '@/views/M4/ReplayPage.vue'
import EvaluationPage from '@/views/M6/EvaluationPage.vue'
import ProfilesPage from '@/views/M6/ProfilesPage.vue'

/**
 * 12 个页面路由一次建齐，与产品方案第 4 章模块边界一一对应。
 * meta.module 标注归属模块，meta.title 供占位页显示。
 * 认领后各自替换 component 为自己的实现，路由路径与 meta 不要改（避免契约漂移）。
 */
const routes: RouteRecordRaw[] = [
  { path: '/', name: 'home', component: PagePlaceholder, props: { title: '首页 · 案例库', owner: 'M3 任务主链路' }, meta: { title: '首页', module: 'M3' } },
  { path: '/login', name: 'login', component: PagePlaceholder, props: { title: '注册与登录', owner: 'M1 账户·项目·权限' }, meta: { title: '登录', module: 'M1' } },
  { path: '/tasks', name: 'tasks', component: PagePlaceholder, props: { title: '任务列表', owner: 'M3 任务主链路' }, meta: { title: '任务', module: 'M3' } },
  { path: '/tasks/new', name: 'task-create', component: PagePlaceholder, props: { title: '创建任务', owner: 'M3 任务主链路' }, meta: { title: '创建任务', module: 'M3' } },
  { path: '/tasks/:id', name: 'task-detail', component: PagePlaceholder, props: { title: '任务详情 · 实时浏览器', owner: 'M3 任务主链路' }, meta: { title: '任务详情', module: 'M3' } },
  { path: '/tasks/:id/approval', name: 'approval', component: PagePlaceholder, props: { title: '人工确认', owner: 'M3 任务主链路' }, meta: { title: '人工确认', module: 'M3' } },
  { path: '/tasks/:id/replay', name: 'replay', component: M4ReplayPage, meta: { title: '回放', module: 'M4' } },
  { path: '/browsers', name: 'browsers', component: M2LiveView, meta: { title: '浏览器', module: 'M2' } },
  { path: '/profiles', name: 'profiles', component: ProfilesPage, meta: { title: 'Profile', module: 'M6' } },
  { path: '/workflows', name: 'workflows', component: PagePlaceholder, props: { title: '工作流', owner: 'M5 工作流' }, meta: { title: '工作流', module: 'M5' } },
  { path: '/evaluation', name: 'evaluation', component: EvaluationPage, meta: { title: '评测', module: 'M6' } },
  { path: '/settings', name: 'settings', component: PagePlaceholder, props: { title: '项目设置', owner: 'M1 账户·项目·权限' }, meta: { title: '设置', module: 'M1' } },
]

export default createRouter({
  history: createWebHistory(),
  routes,
})

export { routes }
