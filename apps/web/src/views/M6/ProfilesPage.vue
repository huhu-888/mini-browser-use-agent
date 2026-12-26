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
        <el-form-item label="当前项目">
          <span v-if="hasProject" class="project-value" :title="projectId">{{ projectId }}</span>
          <span v-else class="project-value muted">未选择</span>
        </el-form-item>
        <el-form-item>
          <el-button @click="goSettings">项目设置</el-button>
          <el-button :disabled="!hasProject" :loading="loading" @click="load">刷新</el-button>
          <el-button type="primary" :disabled="!hasProject" @click="openCreate">
            新建 Profile
          </el-button>
        </el-form-item>
      </el-form>

      <el-alert
        v-if="!hasProject"
        title="请先在项目设置中选择当前项目，再查看和管理 Profile。"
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
        <el-table-column label="操作" width="380" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button link type="primary" @click="openDetail(row)">详情</el-button>
              <el-tooltip
                content="创建临时 M2 会话并真实访问站点探测登录态，约 5-15 秒"
                placement="top"
              >
                <el-button
                  link
                  type="success"
                  :loading="verifyingId === row.profileId"
                  @click="verifyRow(row)"
                >
                  {{ row.status === 'VALID' ? '重新验证' : '验证' }}
                </el-button>
              </el-tooltip>
              <el-tooltip
                :content="canLoad(row) ? '' : '登录态已失效，请先点击「页面登录」或「手工更新」'"
                :disabled="canLoad(row)"
                placement="top"
              >
                <span class="action-tooltip-wrap">
                  <el-button link type="warning" :disabled="!canLoad(row)" @click="openLoad(row)">
                    加载
                  </el-button>
                </span>
              </el-tooltip>
              <el-button link type="primary" @click="openLogin(row)">页面登录</el-button>
              <el-button link type="primary" @click="openStorage(row)">手工更新</el-button>
              <el-button
                link
                type="danger"
                :loading="deletingId === row.profileId"
                @click="removeProfile(row)"
              >
                删除
              </el-button>
            </div>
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

    <el-dialog
      v-model="detailVisible"
      title="Profile 详情"
      width="680px"
      :close-on-click-modal="false"
    >
      <div v-loading="detailLoading" class="dialog-body">
        <el-alert
          v-if="detailError"
          :title="detailError"
          type="error"
          :closable="false"
          show-icon
          class="notice"
        />
        <el-descriptions v-else-if="detailProfile" :column="2" border size="small">
          <el-descriptions-item label="名称">{{ detailProfile.name }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="statusInfo(detailProfile.status).type" size="small">
              {{ statusInfo(detailProfile.status).label }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="站点">{{ detailProfile.site || '-' }}</el-descriptions-item>
          <el-descriptions-item label="版本 / keyVersion">
            v{{ detailProfile.currentVersion }} / {{ detailProfile.keyVersion ?? '-' }}
          </el-descriptions-item>
          <el-descriptions-item label="profileId" :span="2">
            {{ detailProfile.profileId }}
          </el-descriptions-item>
          <el-descriptions-item label="profileRef" :span="2">
            {{ detailProfile.profileRef }}
          </el-descriptions-item>
          <el-descriptions-item label="最近验证">
            {{ formatTime(detailProfile.lastVerifiedAt) }}
          </el-descriptions-item>
          <el-descriptions-item label="最近使用">
            {{ formatTime(detailProfile.lastUsedAt) }}
          </el-descriptions-item>
          <el-descriptions-item label="创建时间">
            {{ formatTime(detailProfile.createdAt) }}
          </el-descriptions-item>
          <el-descriptions-item label="更新时间">
            {{ formatTime(detailProfile.updatedAt) }}
          </el-descriptions-item>
          <el-descriptions-item label="保留截止" :span="2">
            {{ formatTime(detailProfile.retentionUntil) }}
          </el-descriptions-item>
        </el-descriptions>
      </div>
      <template #footer>
        <el-button :loading="detailLoading" @click="refreshDetail">刷新</el-button>
        <el-button type="primary" @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="storageVisible"
      title="更新登录态密文（storage-ref）"
      width="640px"
      :close-on-click-modal="false"
    >
      <el-form :model="storageForm" label-width="140px" @submit.prevent="submitStorage">
        <el-form-item label="Profile">
          <span v-if="storageTarget">
            {{ storageTarget.name }}
            <span class="muted">/ 当前 v{{ storageTarget.currentVersion }}</span>
          </span>
        </el-form-item>
        <el-form-item label="storageStateCipher" required>
          <el-input
            v-model="storageForm.storageStateCipher"
            type="textarea"
            :rows="5"
            placeholder="粘贴 AES-GCM 密文字节的 base64"
          />
        </el-form-item>
        <el-form-item label="keyVersion" required>
          <el-input-number v-model="storageForm.keyVersion" :min="1" :step="1" />
        </el-form-item>
        <el-form-item label="expectedVersion" required>
          <el-input-number v-model="storageForm.expectedVersion" :min="1" :step="1" />
          <span class="form-hint">CAS：须等于当前版本，成功后版本 +1、状态回到未验证。</span>
        </el-form-item>
        <el-form-item label="sha256">
          <div class="sha-field">
            <el-input
              :model-value="storageSha"
              readonly
              placeholder="输入有效 base64 后自动计算（小写 hex）"
            />
            <span v-if="storageShaError" class="form-hint error-text">
              {{ storageShaError }}
            </span>
          </div>
        </el-form-item>
      </el-form>
      <p class="dialog-tip">
        storageStateCipher 是密文字节的 base64；sha256 按解码后的字节在浏览器端计算。更新后旧版本对象保持不变。
      </p>
      <template #footer>
        <el-button @click="storageVisible = false">取消</el-button>
        <el-button type="primary" :loading="storageSaving" @click="submitStorage">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="loadVisible"
      title="加载登录态（load / storageRef）"
      width="620px"
      :close-on-click-modal="false"
    >
      <el-form :model="loadForm" label-width="100px" @submit.prevent="submitLoad">
        <el-form-item label="Profile">
          <span v-if="loadTarget">
            {{ loadTarget.name }}
            <span class="muted">/ {{ loadTarget.profileRef }}</span>
          </span>
        </el-form-item>
        <el-form-item label="purpose">
          <el-select v-model="loadForm.purpose" class="full-width">
            <el-option label="run（正常执行任务）" value="run" />
            <el-option label="verify（登录态验证）" value="verify" />
          </el-select>
          <span class="form-hint">UNVERIFIED 只允许 verify；run 需要 VALID。</span>
        </el-form-item>
        <el-form-item label="sessionId" required>
          <div class="session-field">
            <el-input v-model="loadForm.sessionId" placeholder="例如 sess_ui_..." />
            <el-button link type="primary" @click="regenerateSession">换一个</el-button>
          </div>
        </el-form-item>
      </el-form>
      <el-descriptions v-if="loadResult" :column="2" border size="small" class="load-result">
        <el-descriptions-item label="profileId">{{ loadResult.profileId }}</el-descriptions-item>
        <el-descriptions-item label="profileVersion">
          v{{ loadResult.profileVersion }}
        </el-descriptions-item>
        <el-descriptions-item label="status">
          <el-tag :type="statusInfo(loadResult.status).type" size="small">
            {{ statusInfo(loadResult.status).label }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="expiresAt">
          {{ formatTime(loadResult.expiresAt) }}
        </el-descriptions-item>
        <el-descriptions-item label="storageRef" :span="2">
          已签发（按契约不回显、不落前端存储）
        </el-descriptions-item>
      </el-descriptions>
      <p class="dialog-tip">
        按 C5 契约 §5.2/R3，storageRef 只用于 worker 兑换，不进 URL、日志、事件或前端存储；本入口只验证 load 调用及状态、有效期。
      </p>
      <template #footer>
        <el-button @click="loadVisible = false">关闭</el-button>
        <el-button type="primary" :loading="loadSubmitting" @click="submitLoad">
          加载（签发）
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type {
  CreateProfileRequest,
  LoadProfileRequest,
  ProfileMeta,
  StorageRefResponse,
  VerifyProfileResult,
} from '@contracts/types'
import { getProjectId } from '@/api/session'
import {
  createProfile,
  deleteProfile,
  getProfile,
  listProfiles,
  loadProfile,
  updateStorageRef,
  verifyProfile,
} from './api'

/**
 * Profile 管理页：覆盖 C5 的 list / create / get / delete / storage-ref / load / verify。
 * verify 通过临时 M2 会话真实访问站点探测登录态（同步请求，最长约 12 秒）。
 * redeem 由 M2 worker 直连，observations 由 M3 上报，不在本页提供入口。
 * 当前项目取自 M1 统一会话，请求头由 @/api/client 自动注入。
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

type ProfileLoadResult = Pick<
  StorageRefResponse,
  'profileId' | 'profileVersion' | 'expiresAt' | 'status'
>

const router = useRouter()
const projectId = ref((getProjectId() ?? '').trim())
const hasProject = computed(() => projectId.value.trim().length > 0)
const items = ref<ProfileMeta[]>([])
const loading = ref(false)
const errorText = ref('')

const createVisible = ref(false)
const saving = ref(false)
const deletingId = ref('')
const verifyingId = ref('')
const createForm = reactive({ name: '', site: '' })

const detailVisible = ref(false)
const detailLoading = ref(false)
const detailError = ref('')
const detailProfileId = ref('')
const detailProfile = ref<ProfileMeta | null>(null)

const storageVisible = ref(false)
const storageSaving = ref(false)
const storageTarget = ref<ProfileMeta | null>(null)
const storageSha = ref('')
const storageShaError = ref('')
const storageForm = reactive({
  storageStateCipher: '',
  keyVersion: 1,
  expectedVersion: 1,
})
let storageShaSeq = 0

const loadVisible = ref(false)
const loadSubmitting = ref(false)
const loadTarget = ref<ProfileMeta | null>(null)
const loadResult = ref<ProfileLoadResult | null>(null)
const loadForm = reactive<{ purpose: 'run' | 'verify'; sessionId: string }>({
  purpose: 'verify',
  sessionId: '',
})

const emptyText = computed(() => (hasProject.value ? '暂无 Profile' : '请先在项目设置中选择项目'))

let loadSeq = 0

watch(
  () => storageForm.storageStateCipher,
  () => {
    void refreshStorageSha()
  },
)

async function load() {
  const pid = projectId.value.trim()
  errorText.value = ''
  const seq = ++loadSeq

  if (!pid) {
    items.value = []
    loading.value = false
    return
  }

  loading.value = true
  try {
    const res = await listProfiles()
    if (seq !== loadSeq) return
    items.value = res.items ?? []
  } catch (err) {
    if (seq !== loadSeq) return
    items.value = []
    errorText.value = toMessage(err)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function goSettings() {
  void router.push('/settings')
}

function openLogin(row: ProfileMeta) {
  void router.push({ name: 'profile-login', params: { profileId: row.profileId } })
}

function statusInfo(status: string) {
  return STATUS_META[status as ProfileMeta['status']] ?? { label: status, type: 'info' as const }
}

function canLoad(row: ProfileMeta): boolean {
  return row.status === 'VALID' || row.status === 'UNVERIFIED'
}

function formatTime(ts?: number): string {
  if (ts == null) return '-'
  const date = new Date(ts)
  return Number.isNaN(date.getTime()) ? '-' : date.toLocaleString('zh-CN', { hour12: false })
}

function toMessage(err: unknown): string {
  const raw = err instanceof Error ? err.message : String(err)
  const brace = raw.indexOf('{')
  if (brace >= 0) {
    try {
      const body = JSON.parse(raw.slice(brace)) as Record<string, unknown>
      for (const key of ['detail', 'message', 'title', 'error']) {
        const value = body[key]
        if (typeof value === 'string' && value.trim()) return value
      }
    } catch {
      /* 不是 problem JSON，保留原始错误 */
    }
  }
  return raw
}

function openCreate() {
  createForm.name = ''
  createForm.site = ''
  createVisible.value = true
}

async function fetchDetail() {
  const id = detailProfileId.value
  if (!id) return
  detailLoading.value = true
  detailError.value = ''
  try {
    detailProfile.value = await getProfile(id)
  } catch (err) {
    detailProfile.value = null
    detailError.value = toMessage(err)
  } finally {
    detailLoading.value = false
  }
}

function openDetail(row: ProfileMeta) {
  detailProfileId.value = row.profileId
  detailProfile.value = row
  detailVisible.value = true
  void fetchDetail()
}

async function refreshDetail() {
  if (!detailProfileId.value) return
  await fetchDetail()
}

async function verifyRow(row: ProfileMeta) {
  if (row.status === 'VALID') {
    try {
      await ElMessageBox.confirm(
        `Profile「${row.name}」当前为有效状态，确定重新验证吗？会创建临时浏览器会话真实访问站点，约 5-15 秒。`,
        '重新验证',
        {
          type: 'warning',
          confirmButtonText: '重新验证',
          cancelButtonText: '取消',
        },
      )
    } catch {
      return
    }
  }

  verifyingId.value = row.profileId
  try {
    const result = await verifyProfile(row.profileId)
    const message = `验证完成：${VERIFY_RESULT_LABEL[result.result] ?? result.result}，Profile 状态：${statusInfo(result.profileStatus).label}。`
    ElMessage({
      type: result.result === 'LOGGED_IN' ? 'success' : 'warning',
      message,
    })
    await load()
    if (detailVisible.value && detailProfileId.value === row.profileId) {
      await refreshDetail()
    }
  } catch (err) {
    ElMessage.error(toMessage(err))
  } finally {
    verifyingId.value = ''
  }
}

function decodeCipher(raw: string): { base64: string; bytes: Uint8Array } {
  const normalized = raw.replace(/\s+/g, '')
  if (!normalized) {
    throw new Error('请输入 storageStateCipher（base64）')
  }
  if (!/^[A-Za-z0-9+/]*={0,2}$/.test(normalized)) {
    throw new Error('storageStateCipher 不是有效的 base64')
  }

  let binary: string
  try {
    binary = atob(normalized)
  } catch {
    throw new Error('storageStateCipher 不是有效的 base64')
  }
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i)
  }
  if (bytes.length === 0) {
    throw new Error('storageStateCipher 不能为空')
  }
  return { base64: normalized, bytes }
}

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  if (!window.crypto?.subtle) {
    throw new Error('当前浏览器不支持 Web Crypto，无法计算 sha256')
  }
  const buffer = new ArrayBuffer(bytes.byteLength)
  new Uint8Array(buffer).set(bytes)
  const digest = await window.crypto.subtle.digest('SHA-256', buffer)
  return Array.from(new Uint8Array(digest))
    .map((byte) => byte.toString(16).padStart(2, '0'))
    .join('')
}

async function refreshStorageSha() {
  const seq = ++storageShaSeq
  const raw = storageForm.storageStateCipher
  if (!raw.trim()) {
    storageSha.value = ''
    storageShaError.value = ''
    return
  }

  try {
    const { bytes } = decodeCipher(raw)
    const sha = await sha256Hex(bytes)
    if (seq !== storageShaSeq) return
    storageSha.value = sha
    storageShaError.value = ''
  } catch (err) {
    if (seq !== storageShaSeq) return
    storageSha.value = ''
    storageShaError.value = toMessage(err)
  }
}

function openStorage(row: ProfileMeta) {
  storageTarget.value = row
  storageForm.storageStateCipher = ''
  storageForm.keyVersion = row.keyVersion ?? 1
  storageForm.expectedVersion = row.currentVersion
  storageSha.value = ''
  storageShaError.value = ''
  storageVisible.value = true
}

async function submitStorage() {
  const target = storageTarget.value
  if (!target) return

  if (!Number.isInteger(storageForm.keyVersion) || storageForm.keyVersion < 1) {
    ElMessage.warning('keyVersion 必须是大于等于 1 的整数')
    return
  }
  if (!Number.isInteger(storageForm.expectedVersion) || storageForm.expectedVersion < 1) {
    ElMessage.warning('expectedVersion 必须是大于等于 1 的整数')
    return
  }

  let cipher: { base64: string; bytes: Uint8Array }
  let sha: string
  try {
    cipher = decodeCipher(storageForm.storageStateCipher)
    sha = await sha256Hex(cipher.bytes)
  } catch (err) {
    ElMessage.warning(toMessage(err))
    return
  }

  storageSaving.value = true
  try {
    const updated = await updateStorageRef(target.profileId, {
      storageStateCipher: cipher.base64,
      keyVersion: storageForm.keyVersion,
      expectedVersion: storageForm.expectedVersion,
      sha256: sha,
    })
    ElMessage.success(
      `登录态已更新到 v${updated.currentVersion}，状态：${statusInfo(updated.status).label}`,
    )
    storageVisible.value = false
    await load()
    if (detailVisible.value && detailProfileId.value === target.profileId) {
      await refreshDetail()
    }
  } catch (err) {
    ElMessage.error(toMessage(err))
  } finally {
    storageSaving.value = false
  }
}

function newSessionId(): string {
  return `sess_ui_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
}

function openLoad(row: ProfileMeta) {
  if (!canLoad(row)) {
    ElMessage.warning('登录态已过期或已登出，请先点击「更新登录态」')
    return
  }
  loadTarget.value = row
  loadForm.purpose = row.status === 'VALID' ? 'run' : 'verify'
  loadForm.sessionId = newSessionId()
  loadResult.value = null
  loadVisible.value = true
}

function regenerateSession() {
  loadForm.sessionId = newSessionId()
  loadResult.value = null
}

async function submitLoad() {
  const target = loadTarget.value
  if (!target) return
  const sessionId = loadForm.sessionId.trim()
  if (!sessionId) {
    ElMessage.warning('请输入 sessionId')
    return
  }

  loadSubmitting.value = true
  try {
    const body: LoadProfileRequest = {
      profileRef: target.profileRef,
      sessionId,
      purpose: loadForm.purpose,
    }
    const response = await loadProfile(body)
    // 契约 R3：storageRef 不回显、不落前端存储、不写日志；这里只保留安全的结果字段。
    loadResult.value = {
      profileId: response.profileId,
      profileVersion: response.profileVersion,
      expiresAt: response.expiresAt,
      status: response.status,
    }
    ElMessage.success('storageRef 已签发')
    await load()
    if (detailVisible.value && detailProfileId.value === target.profileId) {
      await refreshDetail()
    }
  } catch (err) {
    ElMessage.error(toMessage(err))
  } finally {
    loadSubmitting.value = false
  }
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
    await createProfile(body)
    ElMessage.success('已创建 Profile')
    createVisible.value = false
    await load()
  } catch (err) {
    ElMessage.error(toMessage(err))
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
    await deleteProfile(row.profileId)
    ElMessage.success('已删除')
    if (detailVisible.value && detailProfileId.value === row.profileId) {
      detailVisible.value = false
      detailProfile.value = null
    }
    await load()
  } catch (err) {
    ElMessage.error(toMessage(err))
  } finally {
    deletingId.value = ''
  }
}

onMounted(() => {
  projectId.value = (getProjectId() ?? '').trim()
  if (projectId.value) void load()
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

.project-value {
  display: inline-block;
  max-width: 320px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: middle;
}

.muted {
  color: #909399;
}

.notice {
  margin-bottom: 12px;
}

.dialog-tip {
  margin: 0;
  color: #909399;
  font-size: 12px;
}

.row-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 4px;
}

.row-actions .el-button {
  margin-left: 0;
}

.action-tooltip-wrap {
  display: inline-flex;
}

.dialog-body {
  min-height: 120px;
}

.form-hint {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
  line-height: 1.5;
}

.error-text {
  color: #f56c6c;
}

.sha-field {
  width: 100%;
}

.full-width {
  width: 100%;
}

.session-field {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}

.load-result {
  margin-top: 12px;
}
</style>
