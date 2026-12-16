<template>
  <div class="profiles-page">
    <el-card shadow="never">
      <template #header>
        <div class="page-head">
          <span class="page-title">Profile 管理</span>
          <el-tag size="small" type="info">M6 · C5</el-tag>
          <span class="page-sub">按项目隔离 · 登录态数据</span>
        </div>
      </template>

      <el-form :inline="true" class="toolbar" @submit.prevent>
        <el-form-item label="项目 ID">
          <el-input
            v-model="projectId"
            class="project-input"
            placeholder="X-Project-Id，例如 proj_demo"
            clearable
            @change="onProjectChange"
            @keyup.enter="load"
          />
        </el-form-item>
        <el-form-item>
          <el-button :disabled="!hasProject" :loading="loading" @click="load">刷新</el-button>
          <el-button type="primary" :disabled="!hasProject" @click="openCreate">
            新建 Profile
          </el-button>
        </el-form-item>
      </el-form>

      <el-alert
        v-if="!hasProject"
        title="先填写项目 ID（X-Project-Id），再查看和管理 Profile。"
        type="info"
        :closable="false"
        show-icon
        class="notice"
      />
      <el-alert
        v-if="errorText"
        :title="errorText"
        type="error"
        :closable="false"
        show-icon
        class="notice"
      />

      <el-table
        v-loading="loading"
        :data="items"
        row-key="profileId"
        :empty-text="emptyText"
      >
        <el-table-column prop="name" label="名称" min-width="160" show-overflow-tooltip />
        <el-table-column label="站点" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.site || '-' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="statusInfo(row.status).type" size="small">
              {{ statusInfo(row.status).label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="版本" width="80">
          <template #default="{ row }">v{{ row.currentVersion }}</template>
        </el-table-column>
        <el-table-column prop="profileRef" label="profileRef" min-width="260" show-overflow-tooltip />
        <el-table-column label="更新时间" width="180">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{ row }">
            <el-button
              link
              type="danger"
              :loading="deletingId === row.profileId"
              @click="removeProfile(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="createVisible"
      title="新建 Profile"
      width="480px"
      :close-on-click-modal="false"
    >
      <el-form :model="createForm" label-width="64px" @submit.prevent="submitCreate">
        <el-form-item label="名称" required>
          <el-input
            v-model="createForm.name"
            maxlength="128"
            show-word-limit
            clearable
            placeholder="例如 淘宝-主账号"
          />
        </el-form-item>
        <el-form-item label="站点">
          <el-input
            v-model="createForm.site"
            maxlength="255"
            clearable
            placeholder="例如 taobao.com（选填）"
          />
        </el-form-item>
      </el-form>
      <p class="dialog-tip">创建后状态为“未验证”，版本从 v1 开始。</p>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { CreateProfileRequest, ProfileMeta } from '@contracts/types'
import { asApiError, problemMessage } from '@/api/client'
import { authState } from '@/stores/auth'
import { createProfile, deleteProfile, listProfiles } from './api'

/**
 * Profile 管理页：只做 C5 的 list / create / delete。
 * storage-ref、load、verify、redeem 等登录态写入和读取接口不在这里。
 */
const PROJECT_KEY = 'm6.profiles.projectId'

const STATUS_META: Record<
  ProfileMeta['status'],
  { label: string; type: 'info' | 'success' | 'warning' | 'danger' }
> = {
  UNVERIFIED: { label: '未验证', type: 'info' },
  VALID: { label: '有效', type: 'success' },
  EXPIRED: { label: '已过期', type: 'warning' },
  LOGGED_OUT: { label: '已登出', type: 'danger' },
}

const route = useRoute()

function firstQueryValue(value: unknown): string {
  if (Array.isArray(value)) {
    return typeof value[0] === 'string' ? value[0] : ''
  }
  return typeof value === 'string' ? value : ''
}

function readStoredProjectId(): string {
  try {
    return window.localStorage.getItem(PROJECT_KEY) ?? ''
  } catch {
    return ''
  }
}

function storeProjectId(value: string): void {
  try {
    if (value) {
      window.localStorage.setItem(PROJECT_KEY, value)
    } else {
      window.localStorage.removeItem(PROJECT_KEY)
    }
  } catch {
    /* 隐私模式下 localStorage 可能不可用，忽略即可 */
  }
}

// 项目上下文以顶部“当前项目”为准：切换项目后 App.vue 会按新 projectId 重新挂载本页，
// 这里优先取全局当前项目，避免旧链接 ?projectId= 或历史本地值把本页留在旧项目上。
// 全局尚未选定项目时才回退到旧链接/本地值；仍保留输入框，允许本页临时手输其它项目 ID。
const projectId = ref(
  (authState.projectId || firstQueryValue(route.query.projectId) || readStoredProjectId()).trim(),
)
const hasProject = computed(() => projectId.value.trim().length > 0)
const items = ref<ProfileMeta[]>([])
const loading = ref(false)
const errorText = ref('')

const createVisible = ref(false)
const saving = ref(false)
const deletingId = ref('')
const createForm = reactive({ name: '', site: '' })

const emptyText = computed(() => (hasProject.value ? '暂无 Profile' : '请先填写项目 ID'))

let loadSeq = 0

async function load() {
  const pid = projectId.value.trim()
  errorText.value = ''
  const seq = ++loadSeq

  if (!pid) {
    items.value = []
    loading.value = false
    return
  }

  storeProjectId(pid)
  loading.value = true
  try {
    const res = await listProfiles(pid)
    if (seq !== loadSeq) return
    items.value = res.items ?? []
  } catch (err) {
    if (seq !== loadSeq) return
    items.value = []
    // 401 由全局回调清理登录态并跳登录页；403 等直接展示 problem.detail/title
    errorText.value = problemMessage(err)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function onProjectChange() {
  projectId.value = projectId.value.trim()
  storeProjectId(projectId.value)
  void load()
}

function statusInfo(status: string) {
  return STATUS_META[status as ProfileMeta['status']] ?? { label: status, type: 'info' as const }
}

function formatTime(ts?: number): string {
  if (ts == null) return '-'
  const date = new Date(ts)
  return Number.isNaN(date.getTime()) ? '-' : date.toLocaleString('zh-CN', { hour12: false })
}

/** 弹窗类错误提示：401 已有全局登录提示与跳转，不重复弹；其余错误展示 problem 文案 */
function notifyError(err: unknown): void {
  if (asApiError(err)?.status === 401) return
  ElMessage.error(problemMessage(err))
}

function openCreate() {
  createForm.name = ''
  createForm.site = ''
  createVisible.value = true
}

async function submitCreate() {
  const name = createForm.name.trim()
  const site = createForm.site.trim()

  if (!name) {
    ElMessage.warning('请输入 Profile 名称')
    return
  }
  if (name.length > 128) {
    ElMessage.warning('名称不能超过 128 个字符')
    return
  }
  if (site.length > 255) {
    ElMessage.warning('站点不能超过 255 个字符')
    return
  }

  const body: CreateProfileRequest = { name }
  if (site) body.site = site

  saving.value = true
  try {
    await createProfile(projectId.value.trim(), body)
    ElMessage.success('已创建 Profile')
    createVisible.value = false
    await load()
  } catch (err) {
    notifyError(err)
  } finally {
    saving.value = false
  }
}

async function removeProfile(row: ProfileMeta) {
  try {
    await ElMessageBox.confirm(
      `确定删除 Profile「${row.name}」吗？删除后不可恢复。`,
      '删除 Profile',
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }

  deletingId.value = row.profileId
  try {
    await deleteProfile(projectId.value.trim(), row.profileId)
    ElMessage.success('已删除')
    await load()
  } catch (err) {
    notifyError(err)
  } finally {
    deletingId.value = ''
  }
}

onMounted(() => {
  storeProjectId(projectId.value)
  if (projectId.value) void load()
})

onBeforeUnmount(() => {
  // 卸载（含切换项目导致的重建）后不再接受在途响应
  loadSeq += 1
})
</script>

<style scoped>
.profiles-page {
  max-width: 1200px;
  margin: 0 auto;
}

.page-head {
  display: flex;
  align-items: center;
  gap: 10px;
}

.page-title {
  font-size: 16px;
  font-weight: 600;
}

.page-sub {
  margin-left: auto;
  color: #909399;
  font-size: 12px;
}

.toolbar {
  margin-bottom: 4px;
}

.project-input {
  width: 300px;
}

.notice {
  margin-bottom: 12px;
}

.dialog-tip {
  margin: 0;
  color: #909399;
  font-size: 12px;
}
</style>
