<template>
  <div class="m2-live">
    <el-card shadow="never" class="m2-card">
      <template #header>
        <div class="card-head">
          <span class="card-title">云浏览器 · 实时画面</span>
          <span class="spacer" />
          <span class="card-sub">M2 · C2 实时画面通道</span>
        </div>
      </template>

      <el-form :inline="true" class="conn-form" @submit.prevent>
        <el-form-item label="项目">
          <el-input v-model="projectIdDraft" placeholder="X-Project-Id" clearable class="w-220" @change="commitProjectId" />
        </el-form-item>
        <el-form-item label="会话">
          <el-input v-model="sessionIdDraft" placeholder="sessionId" clearable class="w-260" @change="commitSessionId" />
        </el-form-item>
      </el-form>

      <p class="form-hint">
        改完按回车或点空白处生效。「连接 / 断开 / 接管控制」都在下方画面右上角，
        它们必须和 socket 待在一起，否则断开时会漏掉「作废在途换票」这一步。
      </p>
    </el-card>

    <SessionStage :session-id="sessionId" :project-id="projectId" />
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { useRoute } from 'vue-router'
import { getProjectId } from '@/api/session'
import SessionStage from './SessionStage.vue'

/**
 * M2 画面页的**页面外壳**：只负责三件事——读 URL、记住上次手输的 projectId、把两个 ID
 * 交给画面组件。WS 握手、帧渲染、键鼠上行、接管全在 `useSessionSocket` + `SessionStage` 里。
 *
 * 之所以要这层壳：`?sessionId=` 是「当前在看哪个会话」的唯一真源（详细设计 §7，
 * 刷新页面、复制链接给同事、浏览器后退三种情况行为一致），而 `useRoute()` 是页面级能力。
 * 画面组件一旦自己读路由，M3 任务详情页就没法内嵌它——那儿没有 `?sessionId=`。
 */

const route = useRoute()

function readQuery(key: string): string {
  const v = route.query[key]
  return typeof v === 'string' ? v : ''
}

/**
 * 记住 projectId 纯属减少手输：这个页面演示时要反复刷新，每次重填一串 UUID 很容易填错，
 * 而填错的表现是 403 / 4403，看起来像「代码坏了」。只是本地便利，不是契约的一部分。
 *
 * 但取值顺序要摆对：统一会话（`mb.projectId`，登录后由 M1 写入）才是权威值。
 * 早先这里只认自己这个 key，结果是「列表页按新项目拉、画面页还在用上次手输的旧 ID」，
 * 换项目后必现 403 而看不出原因。URL 上的 `?projectId=` 排第一，是因为列表页点「观看」
 * 时明确指定了要在哪个项目下看这个会话，那一刻它比任何本地缓存都可信。
 */
const STORAGE_KEY = 'm2.live.projectId'

function readStoredProjectId(): string {
  const unified = getProjectId()
  if (unified) {
    return unified
  }
  try {
    return window.localStorage.getItem(STORAGE_KEY) ?? ''
  } catch {
    return ''
  }
}

function storeProjectId(value: string): void {
  try {
    window.localStorage.setItem(STORAGE_KEY, value)
  } catch {
    /* 隐私模式下 localStorage 会抛，忽略即可 */
  }
}

/** 输入框里正在编辑的值。它和真正传给画面组件的值分开，避免每敲一个字符就重连一次 */
const projectIdDraft = ref(readQuery('projectId') || readStoredProjectId())
const sessionIdDraft = ref(readQuery('sessionId'))

/** 真正生效的值。画面组件监听它，变了就关旧通道、开新通道 */
const projectId = ref(projectIdDraft.value)
const sessionId = ref(sessionIdDraft.value)

function commitProjectId(): void {
  const next = projectIdDraft.value.trim()
  projectId.value = next
  storeProjectId(next)
}

function commitSessionId(): void {
  sessionId.value = sessionIdDraft.value.trim()
}
</script>

<style scoped>
.m2-live {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.m2-card {
  border-radius: 8px;
}

.card-head {
  display: flex;
  align-items: center;
  gap: 10px;
}

.card-title {
  font-weight: 600;
}

.card-sub {
  color: #909399;
  font-size: 12px;
}

.spacer {
  flex: 1;
}

.conn-form {
  margin-bottom: 0;
}

.w-220 {
  width: 220px;
}

.w-260 {
  width: 260px;
}

.form-hint {
  margin: 0;
  color: #909399;
  font-size: 12px;
  line-height: 1.7;
}
</style>
