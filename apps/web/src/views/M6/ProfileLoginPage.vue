<template>
  <div class="profile-login-page">
    <el-card shadow="never">
      <template #header>
        <div class="page-head">
          <el-button link type="primary" @click="goBack">← 返回 Profile 列表</el-button>
          <span class="page-title">Profile 登录</span>
          <el-tag size="small" type="info">M6</el-tag>
          <span v-if="profile" class="page-sub">
            {{ profile.name }} · v{{ profile.currentVersion }}
          </span>
        </div>
      </template>

      <el-alert
        v-if="!hasProject"
        title="请先在项目设置中选择当前项目，再使用 Profile 登录页。"
        type="info"
        :closable="false"
        show-icon
        class="notice"
      />

      <template v-else>
        <el-alert
          v-if="errorText"
          :title="errorText"
          type="error"
          :closable="false"
          show-icon
          class="notice"
        />

        <el-descriptions
          v-if="profile"
          :column="4"
          border
          size="small"
          class="summary"
        >
          <el-descriptions-item label="名称">{{ profile.name }}</el-descriptions-item>
          <el-descriptions-item label="站点">{{ profile.site || '-' }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="statusInfo(profile.status).type" size="small">
              {{ statusInfo(profile.status).label }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="版本">
            v{{ profile.currentVersion }}
          </el-descriptions-item>
        </el-descriptions>

        <el-alert
          title="登录流程：创建会话 → 在画面工具栏点击「接管控制」并完成登录 → 导出并保存登录态 → 停止会话并验证。"
          description="只有控制权在 HUMAN 时才能导出；同一会话只能导出一次。保存失败时请直接重试保存，不要重新导出。"
          type="info"
          :closable="false"
          show-icon
          class="notice"
        />
        <el-alert
          v-if="loginModeNote"
          :title="loginModeNote"
          type="info"
          :closable="false"
          show-icon
          class="notice"
        />

        <el-form label-width="120px" class="login-form" @submit.prevent>
          <el-form-item label="目标站点">
            <el-input
              v-model="loginUrl"
              :disabled="hasSession || creating"
              placeholder="例如 https://example.com 或 example.com"
              clearable
            />
            <div class="form-hint">
              用于自动打开登录页首页；为支持 SSO 跨域跳转，本会话不额外限制导航域名。创建会话后不可修改。
            </div>
          </el-form-item>
          <el-form-item>
            <el-button
              type="primary"
              :loading="creating"
              :disabled="!profile || hasSession || loadingProfile"
              @click="startLoginSession"
            >
              1. 创建登录会话
            </el-button>
            <el-button
              :disabled="!hasSession || !canStop"
              :loading="stopping"
              @click="stopLoginSession"
            >
              {{ saved ? '停止会话' : '取消并停止会话' }}
            </el-button>
          </el-form-item>
        </el-form>

        <el-alert
          v-if="hasSession"
          :title="`登录会话 ${sessionId}`"
          :type="sessionReady ? (controlHolder === 'HUMAN' ? 'success' : 'warning') : 'info'"
          :description="sessionDescription"
          :closable="false"
          show-icon
          class="notice"
        />

        <el-divider />

        <el-form label-width="120px" class="login-form" @submit.prevent>
          <el-form-item label="3. 登录态">
            <el-button
              type="success"
              :loading="exporting"
              :disabled="!canExport"
              @click="exportLoginState"
            >
              {{ exported ? '已导出' : '导出登录态' }}
            </el-button>
            <el-button
              type="primary"
              :loading="saving"
              :disabled="!canSave"
              @click="saveLoginState"
            >
              {{ saveFailed ? '重试保存登录态' : '保存登录态' }}
            </el-button>
            <span class="form-hint">
              <template v-if="saved">已保存到 v{{ profile?.currentVersion }}</template>
              <template v-else-if="exported">已导出，请点击「保存登录态」</template>
              <template v-else>控制权为 HUMAN 时才能导出</template>
            </span>
          </el-form-item>
          <el-form-item label="4. 停止并验证">
            <el-button
              type="primary"
              :loading="verifying"
              :disabled="!saved || verifying"
              @click="verifyAfterLogin"
            >
              停止会话并验证
            </el-button>
            <span class="form-hint">
              保存成功后调用 Profile verify；验证会新建一个临时 M2 会话。
            </span>
          </el-form-item>
        </el-form>

        <div v-if="hasSession && !stageReady" v-loading="true" class="waiting">
          正在启动浏览器会话…
        </div>
        <SessionStage
          v-if="hasSession && stageReady"
          :session-id="sessionId"
          :project-id="projectId"
          :auto-connect="true"
        />

        <el-alert
          v-if="verifyResult"
          :title="`验证结果：${VERIFY_RESULT_LABEL[verifyResult.result]}；Profile 状态：${statusInfo(verifyResult.profileStatus).label}`"
          :type="verifyResult.result === 'LOGGED_IN'
            ? 'success'
            : (verifyResult.result === 'LOGIN_REQUIRED' ? 'warning' : 'info')"
          :closable="false"
          show-icon
          class="notice"
        />
      </template>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import type {
  CreateSessionRequest,
  ProfileMeta,
  SessionResponse,
  SessionStorageState,
  VerifyProfileResult,
} from '@contracts/types'
import { ApiError } from '@/api/client'
import { getProjectId } from '@/api/session'
import SessionStage from '@/views/M2/SessionStage.vue'
import { createSession, stopSession } from '@/views/M2/api'
import {
  actSession,
  exportSessionStorageState,
  getProfile,
  getSession,
  getSessionObservation,
  updateStorageRef,
  verifyProfile,
} from './api'

/**
 * M6 Profile 登录页：
 * 1. 用 M2 会话（带 profileRef 时由 M2 经 C5 load 注入登录态）打开目标站点；
 * 2. 人工在 WS 画面里接管控制并登录；
 * 3. HUMAN 仍持有控制权时从 M2 导出一份 storage-state 密文，原样转存到 C5；
 * 4. 停止登录会话后调用 verify 验证登录态。
 */

const STATUS_META: Record<
  ProfileMeta['status'],
  { label: string; type: 'info' | 'success' | 'warning' | 'danger' }
> = {
  UNVERIFIED: { label: '未验证', type: 'info' },
  VALID: { label: '有效', type: 'success' },
  EXPIRED: { label: '已过期', type: 'warning' },
  LOGGED_OUT: { label: '已登出', type: 'danger' },
}

const VERIFY_RESULT_LABEL: Record<VerifyProfileResult['result'], string> = {
  LOGGED_IN: '已登录',
  LOGIN_REQUIRED: '需要登录',
  UNKNOWN: '无法判断',
}

const route = useRoute()
const router = useRouter()
const profileId = computed(() => String(route.params.profileId ?? ''))
const projectId = ref((getProjectId() ?? '').trim())
const hasProject = computed(() => projectId.value.length > 0)

const profile = ref<ProfileMeta | null>(null)
const loadingProfile = ref(false)
const errorText = ref('')
const loginUrl = ref('')
const loginModeNote = ref('')
const creating = ref(false)
const stopping = ref(false)

const sessionId = ref('')
const session = ref<SessionResponse | null>(null)
const stageReady = ref(false)
const hasSession = computed(() => Boolean(sessionId.value))
const sessionStatus = computed(() => session.value?.status ?? '')
const sessionReady = computed(() => sessionStatus.value === 'READY')
const controlHolder = computed(() => session.value?.control.holder ?? '')
const sessionDescription = computed(() => {
  if (!sessionReady.value) return '正在等待浏览器会话就绪…'
  if (controlHolder.value === 'HUMAN') return '控制方：HUMAN（可以导出登录态）。'
  return '控制方：AGENT。请在下方画面工具栏点击「接管控制」后再登录、导出。'
})

const exported = ref(false)
const exporting = ref(false)
const exportedState = ref<SessionStorageState | null>(null)
const saved = ref(false)
const saving = ref(false)
const saveFailed = ref(false)
const verifying = ref(false)
const verifyResult = ref<VerifyProfileResult | null>(null)

const canExport = computed(
  () =>
    hasSession.value
    && sessionReady.value
    && controlHolder.value === 'HUMAN'
    && !exported.value,
)
const canSave = computed(
  () => Boolean(exported.value && exportedState.value && profile.value) && !saved.value,
)
/** 已导出但尚未保存时禁止停止会话，避免丢掉唯一一份可保存的密文。 */
const canStop = computed(
  () => hasSession.value && !(exported.value && !saved.value) && !verifying.value,
)

let pollTimer: number | undefined
let pollSeq = 0
let disposed = false

function statusInfo(status: string) {
  return STATUS_META[status as ProfileMeta['status']] ?? { label: status, type: 'info' as const }
}

function toMessage(err: unknown): string {
  return err instanceof Error ? err.message : String(err)
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => {
    window.setTimeout(resolve, ms)
  })
}

function normalizeSite(raw: string): URL | null {
  const text = raw.trim()
  if (!text) return null
  const withScheme = /^[a-z][a-z0-9+.-]*:\/\//i.test(text) ? text : `https://${text}`
  let url: URL
  try {
    url = new URL(withScheme)
  } catch {
    throw new Error('目标站点 URL 格式不正确')
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new Error('目标站点只支持 http/https')
  }
  if (!url.hostname) throw new Error('目标站点 URL 缺少主机名')
  return url
}

function buildCreateRequest(
  target: ProfileMeta,
  profileRef: string | undefined,
  purpose: 'run' | 'verify',
): CreateSessionRequest {
  const body: CreateSessionRequest = {
    correlationId: `m6-login-${target.profileId}-v${target.currentVersion}`,
    purpose,
    viewport: { width: 1280, height: 720 },
    recording: { enabled: false },
    idleTimeoutSeconds: 900,
  }
  if (profileRef) body.profileRef = profileRef
  return body
}

function stopPolling() {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer)
    pollTimer = undefined
  }
}

function startPolling() {
  stopPolling()
  pollTimer = window.setInterval(() => {
    void refreshSession()
  }, 1200)
}

function clearLocalSession() {
  stopPolling()
  sessionId.value = ''
  session.value = null
  stageReady.value = false
}

async function stopSessionQuietly(id: string) {
  try {
    await stopSession(id)
  } catch (err) {
    // stop 是幂等接口；404 说明会话已经被回收，不再当成失败。
    if (!(err instanceof ApiError && err.status === 404)) throw err
  }
}

async function discardSession() {
  const id = sessionId.value
  if (id) {
    try {
      await stopSessionQuietly(id)
    } catch {
      /* 清理失败不覆盖主错误 */
    }
  }
  clearLocalSession()
}

async function refreshProfile() {
  if (!profileId.value) return
  try {
    profile.value = await getProfile(profileId.value)
  } catch {
    /* 保留当前展示，下一次操作时再报告接口错误 */
  }
}

async function loadProfileDetail() {
  if (!profileId.value) {
    errorText.value = '缺少 profileId'
    profile.value = null
    return
  }
  loadingProfile.value = true
  errorText.value = ''
  try {
    const target = await getProfile(profileId.value)
    profile.value = target
    if (!loginUrl.value.trim()) loginUrl.value = target.site ?? ''
  } catch (err) {
    profile.value = null
    errorText.value = toMessage(err)
  } finally {
    loadingProfile.value = false
  }
}

async function waitUntilReady(id: string): Promise<SessionResponse> {
  const deadline = Date.now() + 30000
  for (;;) {
    if (disposed) throw new Error('页面已关闭')
    const current = await getSession(id)
    if (sessionId.value === id) session.value = current
    if (current.status === 'READY') return current
    if (current.status === 'FAILED') {
      const reason = current.failReason?.message ?? current.failReason?.code ?? '未知原因'
      throw new Error(`会话启动失败：${reason}`)
    }
    if (current.status === 'STOPPING' || current.status === 'STOPPED') {
      throw new Error('会话启动后已被停止')
    }
    if (Date.now() > deadline) throw new Error('等待会话就绪超时（30 秒）')
    await sleep(600)
  }
}

async function navigateToTarget(id: string, url: URL) {
  const obs = await getSessionObservation(id)
  const result = await actSession(id, {
    action: 'navigate',
    observationId: obs.observationId,
    url: url.toString(),
    expectedVersion: obs.control.version,
  })
  if (!result.ok) {
    throw new Error(result.error?.message || `导航失败（${result.error?.code ?? '未知错误'}）`)
  }
}

async function refreshSession() {
  const id = sessionId.value
  if (!id) return
  const seq = ++pollSeq
  try {
    const current = await getSession(id)
    if (id !== sessionId.value || seq !== pollSeq) return
    session.value = current
    if (current.status === 'FAILED' || current.status === 'STOPPED') {
      if (current.status === 'FAILED') {
        const reason = current.failReason?.message ?? current.failReason?.code ?? '未知原因'
        errorText.value = `登录会话失败：${reason}`
      }
      stageReady.value = false
      clearLocalSession()
    }
  } catch (err) {
    if (err instanceof ApiError && err.status === 404 && id === sessionId.value) {
      clearLocalSession()
      errorText.value = '登录会话已不存在（可能因空闲已被回收），请重新创建。'
    }
  }
}

async function startLoginSession() {
  const target = profile.value
  if (!target) return
  if (hasSession.value) {
    ElMessage.warning('当前已有登录会话，请先停止后再新建。')
    return
  }

  let url: URL | null = null
  try {
    url = normalizeSite(loginUrl.value)
  } catch (err) {
    ElMessage.warning(toMessage(err))
    return
  }

  creating.value = true
  errorText.value = ''
  loginModeNote.value = ''
  verifyResult.value = null
  exported.value = false
  exportedState.value = null
  saved.value = false
  saveFailed.value = false

  try {
    let created: SessionResponse
    const useProfileRef = target.status === 'UNVERIFIED' || target.status === 'VALID'
    if (useProfileRef) {
      const purpose: 'run' | 'verify' = target.status === 'UNVERIFIED' ? 'verify' : 'run'
      try {
        created = await createSession(buildCreateRequest(target, target.profileRef, purpose))
        loginModeNote.value =
          target.status === 'UNVERIFIED'
            // 不能用「已使用登录态」：UNVERIFIED 的 Profile 从未验证过，存储态可能是空的，
            // 说成已登录会让人以为进去就是登录后的页面，实际打开仍是登录页。只陈述"加载了存储态"这个事实。
            ? '已加载当前 Profile 的存储态（该 Profile 尚未验证，可能仍需要重新登录）。'
            : '当前 Profile 为有效状态，登录会话已加载现有登录态；保存后会生成新版本。'
      } catch (err) {
        if (
          err instanceof ApiError
          && err.status === 409
          && (
            err.code === 'profile-login-required'
            || err.code === 'profile-not-verified'
          )
        ) {
          loginModeNote.value = '加载当前 Profile 的登录态失败，已改用匿名会话打开登录页面。'
          created = await createSession(buildCreateRequest(target, undefined, 'verify'))
        } else if (err instanceof ApiError && err.code === 'profile-version-conflict') {
          await refreshProfile()
          throw new Error(`${toMessage(err)}（已刷新 Profile 版本，请重新点击创建）`)
        } else {
          throw err
        }
      }
    } else {
      created = await createSession(buildCreateRequest(target, undefined, 'verify'))
      loginModeNote.value =
        target.status === 'EXPIRED' || target.status === 'LOGGED_OUT'
          ? '当前登录态已失效，C5 不允许加载；已用匿名会话打开登录页面，登录并保存后生成新版本。'
          : '已用匿名会话打开登录页面；保存后会生成新版本。'
    }

    sessionId.value = created.sessionId
    session.value = created
    stageReady.value = false
    await waitUntilReady(created.sessionId)
    if (disposed) return
    stageReady.value = true
    startPolling()
    if (url) {
      try {
        await navigateToTarget(created.sessionId, url)
      } catch (err) {
        errorText.value = `打开目标站点失败：${toMessage(err)}`
      }
    }
  } catch (err) {
    errorText.value = toMessage(err)
    await discardSession()
  } finally {
    creating.value = false
  }
}

async function exportLoginState() {
  const id = sessionId.value
  if (!id) return
  if (exported.value) {
    ElMessage.info('本会话已经导出过登录态；如果保存失败，请直接重试保存。')
    return
  }

  exporting.value = true
  errorText.value = ''
  try {
    const current = await getSession(id)
    if (id !== sessionId.value) return
    session.value = current
    if (current.status !== 'READY') throw new Error('会话尚未就绪，无法导出登录态')
    if (current.control.holder !== 'HUMAN') {
      throw new Error('请先点击画面工具栏的「接管控制」，控制方变为 HUMAN 后再导出登录态。')
    }
    const state = await exportSessionStorageState(id)
    exportedState.value = state
    exported.value = true
    saved.value = false
    saveFailed.value = false
    ElMessage.success('登录态已导出，请点击「保存登录态」。保存失败时请直接重试保存，不要重新导出。')
  } catch (err) {
    errorText.value = toMessage(err)
  } finally {
    exporting.value = false
  }
}

async function saveLoginState() {
  const target = profile.value
  const state = exportedState.value
  if (!target || !state || saved.value) return

  saving.value = true
  errorText.value = ''
  try {
    const updated = await updateStorageRef(target.profileId, {
      storageStateCipher: state.storageStateCipher,
      keyVersion: state.keyVersion,
      expectedVersion: target.currentVersion,
      sha256: state.sha256,
    })
    profile.value = updated
    saved.value = true
    saveFailed.value = false
    exportedState.value = null
    ElMessage.success(
      `登录态已保存为 v${updated.currentVersion}，状态：${statusInfo(updated.status).label}。请停止会话并验证。`,
    )
  } catch (err) {
    saveFailed.value = true
    errorText.value = `保存登录态失败：${toMessage(err)}`
    if (err instanceof ApiError && err.code === 'profile-version-conflict') {
      await refreshProfile()
      errorText.value =
        `保存登录态失败：Profile 版本已变化，已刷新到 v${profile.value?.currentVersion ?? '-'}；`
        + '请确认后重试保存（不要重新导出）。'
    }
  } finally {
    saving.value = false
  }
}

async function stopLoginSession() {
  const id = sessionId.value
  if (!id) return
  stopping.value = true
  errorText.value = ''
  try {
    await stopSessionQuietly(id)
    if (sessionId.value === id) clearLocalSession()
  } catch (err) {
    errorText.value = toMessage(err)
  } finally {
    stopping.value = false
  }
}

async function verifyAfterLogin() {
  const target = profile.value
  if (!target || !saved.value) return

  verifying.value = true
  errorText.value = ''
  try {
    const id = sessionId.value
    if (id) {
      await stopSessionQuietly(id)
      if (sessionId.value === id) clearLocalSession()
    }
    const result = await verifyProfile(target.profileId)
    verifyResult.value = result
    ElMessage({
      type: result.result === 'LOGGED_IN' ? 'success' : 'warning',
      message:
        `验证完成：${VERIFY_RESULT_LABEL[result.result]}；`
        + `Profile 状态：${statusInfo(result.profileStatus).label}。`,
    })
    await refreshProfile()
  } catch (err) {
    errorText.value = toMessage(err)
  } finally {
    verifying.value = false
  }
}

function goBack() {
  void router.push('/profiles')
}

watch(
  () => route.params.profileId,
  () => {
    const id = sessionId.value
    if (id) void stopSessionQuietly(id).catch(() => {})
    clearLocalSession()
    profile.value = null
    loginUrl.value = ''
    loginModeNote.value = ''
    exported.value = false
    exportedState.value = null
    saved.value = false
    verifyResult.value = null
    void loadProfileDetail()
  },
)

onMounted(() => {
  void loadProfileDetail()
})

onBeforeUnmount(() => {
  disposed = true
  stopPolling()
  const id = sessionId.value
  if (id) void stopSessionQuietly(id).catch(() => {})
  exportedState.value = null
})
</script>

<style scoped>
.profile-login-page {
  max-width: 1300px;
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

.notice {
  margin-bottom: 12px;
}

.summary {
  margin-bottom: 12px;
}

.login-form {
  margin-top: 4px;
}

.form-hint {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
  line-height: 1.5;
}

.waiting {
  min-height: 220px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #909399;
}
</style>
