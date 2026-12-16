<template>
  <el-container class="app-shell">
    <!-- 登录页不展示用户/项目区域，避免未认证时触发任何依赖项目上下文的请求 -->
    <el-header v-if="!isLoginPage" class="app-header">
      <div class="brand" @click="goHome">Mini Browser Use Agent</div>
      <el-tag v-if="route.meta.module" size="small" type="info">{{ route.meta.module }}</el-tag>
      <div class="spacer"></div>
      <template v-if="showUserArea">
        <ProjectSwitcher v-if="authState.ready && authState.projects.length > 0" />
        <span class="user-email" :title="currentUserLabel">{{ currentUserLabel }}</span>
        <el-button size="small" @click="handleLogout">退出登录</el-button>
      </template>
    </el-header>
    <el-main class="app-main">
      <ProjectSwitcher v-if="showOnboarding" onboarding />
      <!-- 以 项目 + 路由 作为 key：切换项目时强制重建当前页面（重新拉取项目作用域数据），
           同时保持不同路由参数（如 /tasks/:id/replay）之间正常重建 -->
      <router-view v-else :key="viewKey" />
    </el-main>
  </el-container>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ProjectSwitcher from '@/components/ProjectSwitcher.vue'
import { authState, currentUserLabel, logout } from '@/stores/auth'

const route = useRoute()
const router = useRouter()

const isLoginPage = computed(() => route.name === 'login')

/** 登录页不显示用户/项目区；其余页面在已登录状态下显示 */
const showUserArea = computed(() => !isLoginPage.value && !!authState.token)

/** 已登录但没有任何项目：主区域展示创建项目引导，而不是让业务页面以空 projectId 发请求吃 403 */
const showOnboarding = computed(
  () => !isLoginPage.value && authState.ready && authState.projects.length === 0,
)

const viewKey = computed(() => `${String(route.name ?? '')}::${route.path}::${authState.projectId}`)

function goHome(): void {
  if (route.path !== '/') {
    void router.push('/')
  }
}

function handleLogout(): void {
  logout()
  void router.replace({ name: 'login' })
}
</script>

<style>
html,
body,
#app {
  margin: 0;
  height: 100%;
}
</style>

<style scoped>
.app-shell {
  height: 100%;
}
.app-header {
  display: flex;
  align-items: center;
  gap: 12px;
  background: #fff;
  border-bottom: 1px solid #e5e7eb;
}
.brand {
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.spacer {
  flex: 1;
}
.user-email {
  color: #606266;
  font-size: 13px;
  margin-left: 4px;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.app-main {
  background: #f5f7fa;
  padding: 20px;
}
</style>
