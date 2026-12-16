<template>
  <div class="evaluation-page">
    <el-card shadow="never">
      <template #header>
        <div class="page-head">
          <span class="page-title">评测中心</span>
          <el-tag size="small" type="info">M6 · C6</el-tag>
          <span class="page-sub">MiniWoB++ 子集评测 · 可复现报告</span>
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
            @keyup.enter="load()"
          />
        </el-form-item>
        <el-form-item>
          <el-button :disabled="!hasProject" :loading="loading" @click="load()">刷新</el-button>
          <el-button type="primary" :disabled="!hasProject" @click="openCreate">
            新建评测
          </el-button>
        </el-form-item>
      </el-form>

      <el-alert
        v-if="!hasProject"
        title="先填写项目 ID（X-Project-Id），再查看和创建评测批次。"
        type="info"
        :closable="false"
        show-icon
        class="notice"
      />
      <div v-if="errorText" class="error-bar">
        <el-alert
          :title="errorText"
          type="error"
          :closable="false"
          show-icon
          class="notice"
        />
        <el-button size="small" :loading="loading" @click="load()">重试</el-button>
      </div>

      <el-table v-loading="loading" :data="runs" row-key="runId" :empty-text="emptyText">
        <el-table-column prop="runId" label="runId" min-width="190" show-overflow-tooltip />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="statusInfo(row.status).type" size="small">
              {{ statusInfo(row.status).label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="模式" width="80">
          <template #default="{ row }">{{ row.mode === 'formal' ? '正式' : '开发' }}</template>
        </el-table-column>
        <el-table-column label="任务集 / 子集" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.tasksetVersion }} / {{ row.subsetId }}</template>
        </el-table-column>
        <el-table-column label="模型 / Prompt" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.modelVersion }} / {{ row.promptVersion }}</template>
        </el-table-column>
        <el-table-column label="进度" width="110">
          <template #default="{ row }">{{ row.finishedTasks }} / {{ row.totalTasks }}</template>
        </el-table-column>
        <el-table-column label="Profile" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            {{ profileLabel(row) }}
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="190" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row.runId)">详情</el-button>
            <el-button
              link
              type="danger"
              :disabled="!isActive(row.status)"
              :loading="cancellingId === row.runId"
              @click="cancelRun(row)"
            >
              取消
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="createVisible"
      title="新建评测批次"
      width="620px"
      :close-on-click-modal="false"
    >
      <el-form :model="createForm" label-width="110px" @submit.prevent="submitCreate">
        <el-form-item label="tasksetVersion" required>
          <el-input v-model="createForm.tasksetVersion" placeholder="例如 miniwob_v1" />
        </el-form-item>
        <el-form-item label="subsetId" required>
          <el-input v-model="createForm.subsetId" placeholder="例如 subset_miniwob_20" />
        </el-form-item>
        <el-form-item label="modelVersion" required>
          <el-input v-model="createForm.modelVersion" placeholder="例如 mock-v1" />
        </el-form-item>
        <el-form-item label="promptVersion" required>
          <el-input v-model="createForm.promptVersion" placeholder="例如 prompt-v1" />
        </el-form-item>
        <el-form-item label="mode" required>
          <el-select v-model="createForm.mode" style="width: 180px">
            <el-option label="开发评测（dev）" value="dev" />
            <el-option label="正式报告（formal）" value="formal" />
          </el-select>
        </el-form-item>
        <el-form-item label="maxSteps">
          <el-input v-model="createForm.maxSteps" placeholder="默认 20" />
        </el-form-item>
        <el-form-item label="maxBudget">
          <el-input v-model="createForm.maxBudget" placeholder="CNY，例如 10（选填）" />
        </el-form-item>
        <el-form-item label="taskIds">
          <el-input
            v-model="createForm.taskIds"
            type="textarea"
            :rows="3"
            placeholder="每行或逗号分隔；不填表示整个 subset"
          />
        </el-form-item>
        <el-form-item label="profileId">
          <el-input
            v-model="createForm.profileId"
            placeholder="C5 Profile ID（选填，需与 profileVersion 成对）"
          />
        </el-form-item>
        <el-form-item label="profileVersion">
          <el-input v-model="createForm.profileVersion" placeholder="Profile 当前版本，例如 1" />
        </el-form-item>
      </el-form>
      <p class="dialog-tip">不传 taskIds 时后端使用固定默认子集。未知字段或非法值会被拒绝。</p>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">创建并运行</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="detailVisible"
      title="评测批次详情"
      width="1100px"
      top="5vh"
      :close-on-click-modal="false"
    >
      <div v-loading="detailLoading">
        <div v-if="detailError" class="error-bar">
          <el-alert
            :title="detailError"
            type="error"
            :closable="false"
            show-icon
            class="notice"
          />
          <el-button size="small" :loading="detailLoading" @click="retryDetail">重试</el-button>
        </div>
        <template v-if="detailRun">
          <el-descriptions :column="3" border size="small" class="detail-card">
            <el-descriptions-item label="runId" :span="2">{{ detailRun.runId }}</el-descriptions-item>
            <el-descriptions-item label="状态">
              <el-tag :type="statusInfo(detailRun.status).type" size="small">
                {{ statusInfo(detailRun.status).label }}
              </el-tag>
            </el-descriptions-item>
            <el-descriptions-item label="任务集 / 子集" :span="2">
              {{ detailRun.tasksetVersion }} / {{ detailRun.subsetId }}
            </el-descriptions-item>
            <el-descriptions-item label="模式">
              {{ detailRun.mode === 'formal' ? '正式报告' : '开发评测' }}
            </el-descriptions-item>
            <el-descriptions-item label="模型 / Prompt" :span="2">
              {{ detailRun.modelVersion }} / {{ detailRun.promptVersion }}
            </el-descriptions-item>
            <el-descriptions-item label="进度">
              {{ detailRun.finishedTasks }} / {{ detailRun.totalTasks }}
            </el-descriptions-item>
            <el-descriptions-item label="Profile" :span="2">
              {{ profileLabel(detailRun) }}
            </el-descriptions-item>
            <el-descriptions-item label="预算 / 步数">
              {{ detailRun.maxBudget ?? '-' }} CNY / {{ detailRun.maxSteps ?? '-' }} 步
            </el-descriptions-item>
            <el-descriptions-item label="创建时间">{{ formatTime(detailRun.createdAt) }}</el-descriptions-item>
            <el-descriptions-item label="开始时间">{{ formatTime(detailRun.startedAt) }}</el-descriptions-item>
            <el-descriptions-item label="结束时间">{{ formatTime(detailRun.finishedAt) }}</el-descriptions-item>
          </el-descriptions>

          <div v-if="detailRun.taskIds && detailRun.taskIds.length" class="task-ids">
            <span class="section-label">显式任务：</span>
            <el-tag v-for="taskId in detailRun.taskIds" :key="taskId" size="small" class="task-tag">
              {{ taskId }}
            </el-tag>
          </div>

          <div class="section-head">
            <span class="section-label">任务结果</span>
            <span class="section-sub">共 {{ detailTasks.length }} 条</span>
          </div>
          <el-table :data="detailTasks" row-key="taskId" size="small" max-height="280">
            <el-table-column prop="taskId" label="taskId" min-width="160" show-overflow-tooltip />
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag :type="taskStatusInfo(row.status).type" size="small">
                  {{ taskStatusInfo(row.status).label }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="判定" width="90">
              <template #default="{ row }">
                <el-tag v-if="row.outcome" :type="outcomeInfo(row.outcome).type" size="small">
                  {{ outcomeInfo(row.outcome).label }}
                </el-tag>
                <span v-else>-</span>
              </template>
            </el-table-column>
            <el-table-column label="失败分类" width="130">
              <template #default="{ row }">{{ categoryLabel(row.failureCategory) }}</template>
            </el-table-column>
            <el-table-column prop="attempt" label="尝试" width="65" />
            <el-table-column prop="steps" label="步数" width="65" />
            <el-table-column label="耗时(ms)" width="90">
              <template #default="{ row }">{{ row.latencyMs ?? '-' }}</template>
            </el-table-column>
            <el-table-column label="成本(CNY)" width="110">
              <template #default="{ row }">{{ row.cost == null ? '-' : row.cost.toFixed(6) }}</template>
            </el-table-column>
            <el-table-column prop="m3RunId" label="m3RunId" min-width="180" show-overflow-tooltip />
          </el-table>

          <template v-if="isTerminal(detailRun.status)">
            <div class="section-head">
              <span class="section-label">评测报告</span>
              <span class="section-sub">仅统计已判定任务</span>
            </div>
            <div v-if="reportError" class="error-bar">
              <el-alert
                :title="reportError"
                type="error"
                :closable="false"
                show-icon
                class="notice"
              />
              <el-button size="small" :loading="detailLoading" @click="retryDetail">重试</el-button>
            </div>
            <template v-if="detailReport">
              <div class="report-grid">
                <div class="stat">
                  <div class="stat-label">成功数 / 有效任务</div>
                  <div class="stat-value">{{ successCount }} / {{ detailReport.effectiveTasks }}</div>
                </div>
                <div class="stat">
                  <div class="stat-label">成功率</div>
                  <div class="stat-value">{{ formatRate(detailReport.successRate) }}</div>
                </div>
                <div class="stat">
                  <div class="stat-label">无效任务</div>
                  <div class="stat-value">{{ detailReport.invalidTasks }}</div>
                </div>
                <div class="stat">
                  <div class="stat-label">总成本 (CNY)</div>
                  <div class="stat-value">{{ formatMoney(detailReport.totalCost) }}</div>
                </div>
                <div class="stat">
                  <div class="stat-label">单任务成本 (CNY)</div>
                  <div class="stat-value">{{ formatMoney(detailReport.costPerTask) }}</div>
                </div>
                <div class="stat">
                  <div class="stat-label">P50 / P95 延迟 (ms)</div>
                  <div class="stat-value">{{ detailReport.p50LatencyMs ?? '-' }} / {{ detailReport.p95LatencyMs ?? '-' }}</div>
                </div>
              </div>
              <p class="report-rule">无效任务规则：{{ detailReport.invalidTaskRule }}</p>
              <div class="distribution">
                <el-tag
                  v-for="item in detailReport.failureDistribution"
                  :key="item.failureCategory"
                  :type="item.failureCategory === 'NONE' ? 'success' : 'info'"
                  size="small"
                  class="task-tag"
                >
                  {{ categoryLabel(item.failureCategory) }}：{{ item.count }}
                </el-tag>
              </div>
            </template>
          </template>
        </template>
      </div>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
        <el-button
          v-if="detailRun && isActive(detailRun.status)"
          type="danger"
          :loading="cancellingId === detailRun.runId"
          @click="cancelRun(detailRun)"
        >
          取消批次
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { EvalReport, EvalRun, EvalRunRequest, EvalTaskResult } from '@contracts/types'
import { asApiError, problemMessage } from '@/api/client'
import {
  cancelEvalRun,
  createEvalRun,
  getEvalReport,
  getEvalRun,
  listEvalRuns,
  listEvalTasks,
} from './api'

const PROJECT_KEY = 'm6.eval.projectId'
const POLL_INTERVAL_MS = 2000
const REQUEST_TIMEOUT_MS = 10_000

type TagType = 'info' | 'success' | 'warning' | 'danger'

const RUN_STATUS_META: Record<EvalRun['status'], { label: string; type: TagType }> = {
  QUEUED: { label: '排队中', type: 'info' },
  RUNNING: { label: '运行中', type: 'warning' },
  SUCCEEDED: { label: '已成功', type: 'success' },
  FAILED: { label: '批次失败', type: 'danger' },
  CANCELLED: { label: '已取消', type: 'info' },
}

const TASK_STATUS_META: Record<EvalTaskResult['status'], { label: string; type: TagType }> = {
  QUEUED: { label: '排队中', type: 'info' },
  RUNNING: { label: '运行中', type: 'warning' },
  SUCCEEDED: { label: '已成功', type: 'success' },
  FAILED: { label: '已失败', type: 'danger' },
  ERROR: { label: '错误', type: 'danger' },
  CANCELLED: { label: '已取消', type: 'info' },
}

const OUTCOME_META: Record<NonNullable<EvalTaskResult['outcome']>, { label: string; type: TagType }> = {
  SUCCESS: { label: '成功', type: 'success' },
  FAILED: { label: '失败', type: 'danger' },
  ERROR: { label: '错误', type: 'danger' },
}

const CATEGORY_LABELS: Record<string, string> = {
  NONE: '无',
  MODEL_ACTION_ERROR: '模型动作错误',
  SELECTOR_NOT_FOUND: '选择器未找到',
  TIMEOUT: '超时',
  BUDGET_EXCEEDED: '预算超限',
  ENV_ERROR: '环境错误',
  JUDGE_UNCERTAIN: '判定不确定',
  CONTROL_CONFLICT: '控制冲突',
  LOGIN_REQUIRED: '登录态无效',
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

const projectId = ref((firstQueryValue(route.query.projectId) || readStoredProjectId()).trim())
const hasProject = computed(() => projectId.value.trim().length > 0)
const runs = ref<EvalRun[]>([])
const loading = ref(false)
const errorText = ref('')
const emptyText = computed(() => (hasProject.value ? '暂无评测批次' : '请先填写项目 ID'))

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({
  tasksetVersion: 'miniwob_v1',
  subsetId: 'subset_miniwob_20',
  modelVersion: 'mock-v1',
  promptVersion: 'prompt-v1',
  mode: 'dev' as EvalRunRequest['mode'],
  maxSteps: '20',
  maxBudget: '',
  taskIds: '',
  profileId: '',
  profileVersion: '',
})

const detailVisible = ref(false)
const detailRun = ref<EvalRun | null>(null)
const detailTasks = ref<EvalTaskResult[]>([])
const detailReport = ref<EvalReport | null>(null)
const detailError = ref('')
const reportError = ref('')
const detailLoading = ref(false)
const cancellingId = ref('')

let loadSeq = 0
let detailSeq = 0
let pollTimer: number | undefined
/** 生命周期/项目切换代数：旧定时器与旧项目在途请求的回调一律失效。 */
let pollEpoch = 0
let listInFlight = false
let detailInFlight = false
let stopped = false
/** 401 后停止自动轮询，等待全局跳转登录；手动「重试」可重新启动。 */
let pollBlocked = false
let detailRunId = ''

const successCount = computed(
  () => detailReport.value?.failureDistribution.find((item) => item.failureCategory === 'NONE')?.count ?? 0,
)

function isActive(status: EvalRun['status']): boolean {
  return status === 'QUEUED' || status === 'RUNNING'
}

function isTerminal(status: EvalRun['status']): boolean {
  return status === 'SUCCEEDED' || status === 'FAILED' || status === 'CANCELLED'
}

function statusInfo(status: string) {
  return RUN_STATUS_META[status as EvalRun['status']] ?? { label: status, type: 'info' as const }
}

function taskStatusInfo(status: string) {
  return TASK_STATUS_META[status as EvalTaskResult['status']] ?? { label: status, type: 'info' as const }
}

function outcomeInfo(outcome: string) {
  return OUTCOME_META[outcome as NonNullable<EvalTaskResult['outcome']>] ?? {
    label: outcome,
    type: 'info' as const,
  }
}

function categoryLabel(category?: string): string {
  if (!category) return '-'
  return CATEGORY_LABELS[category] ?? category
}

function profileLabel(run: EvalRun): string {
  return run.profileId ? `${run.profileId} @ v${run.profileVersion ?? '?'}` : '匿名'
}

function formatTime(ts?: number): string {
  if (ts == null) return '-'
  const date = new Date(ts)
  return Number.isNaN(date.getTime()) ? '-' : date.toLocaleString('zh-CN', { hour12: false })
}

function formatRate(rate: number): string {
  return `${(rate * 100).toFixed(2)}%`
}

function formatMoney(value: number): string {
  return value.toFixed(6)
}

function toMessage(err: unknown): string {
  return problemMessage(err)
}

function noteAuthFailure(err: unknown): boolean {
  if (asApiError(err)?.status !== 401) return false
  pollBlocked = true
  clearPollTimer()
  return true
}

function withTimeout<T>(task: Promise<T>, timeoutMs = REQUEST_TIMEOUT_MS): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const timer = window.setTimeout(() => reject(new Error('请求超时，请检查网络后重试')), timeoutMs)
    task.then(
      (value) => {
        window.clearTimeout(timer)
        resolve(value)
      },
      (err) => {
        window.clearTimeout(timer)
        reject(err)
      },
    )
  })
}

function clearPollTimer() {
  if (pollTimer != null) {
    window.clearTimeout(pollTimer)
    pollTimer = undefined
  }
}

function hasActiveRun(): boolean {
  const listActive = runs.value.some((run) => isActive(run.status))
  const detailActive = detailVisible.value && detailRun.value != null && isActive(detailRun.value.status)
  return listActive || detailActive
}

function schedulePoll() {
  clearPollTimer()
  if (stopped || pollBlocked || !hasProject.value || !hasActiveRun()) return
  const epoch = pollEpoch
  pollTimer = window.setTimeout(() => {
    pollTimer = undefined
    if (stopped || pollBlocked || epoch !== pollEpoch || !hasActiveRun()) return
    void pollOnce()
  }, POLL_INTERVAL_MS)
}

async function pollOnce() {
  if (stopped || pollBlocked || !hasProject.value || !hasActiveRun()) {
    schedulePoll()
    return
  }
  const jobs: Promise<void>[] = []
  if (!listInFlight) jobs.push(load(true))
  if (
    detailVisible.value &&
    detailRun.value &&
    isActive(detailRun.value.status) &&
    !detailInFlight
  ) {
    jobs.push(loadDetail(detailRun.value.runId, true))
  }
  await Promise.all(jobs)
  // load/loadDetail 的 finally 也会调度；这里兜底，避免两份请求都因在途被跳过时定时器丢失。
  schedulePoll()
}

async function load(silent = false) {
  if (silent && (stopped || pollBlocked || listInFlight)) return
  const pid = projectId.value.trim()
  const seq = ++loadSeq
  if (!silent) {
    pollBlocked = false
    loading.value = true
    errorText.value = ''
  }

  if (!pid) {
    runs.value = []
    loading.value = false
    listInFlight = false
    errorText.value = ''
    clearPollTimer()
    return
  }

  listInFlight = true
  storeProjectId(pid)
  try {
    const res = await withTimeout(listEvalRuns(pid))
    if (seq !== loadSeq) return
    runs.value = res.items ?? []
    errorText.value = ''
  } catch (err) {
    if (seq !== loadSeq) return
    noteAuthFailure(err)
    errorText.value = toMessage(err)
  } finally {
    if (seq === loadSeq) {
      listInFlight = false
      loading.value = false
      if (!pollBlocked) schedulePoll()
    }
  }
}

function onProjectChange() {
  projectId.value = projectId.value.trim()
  storeProjectId(projectId.value)
  pollEpoch += 1
  pollBlocked = false
  clearPollTimer()
  loadSeq += 1
  listInFlight = false
  loading.value = false
  detailSeq += 1
  detailInFlight = false
  detailLoading.value = false
  detailRunId = ''
  detailVisible.value = false
  detailRun.value = null
  detailTasks.value = []
  detailReport.value = null
  detailError.value = ''
  reportError.value = ''
  runs.value = []
  errorText.value = ''
  void load()
}

function openCreate() {
  if (!hasProject.value) {
    ElMessage.warning('请先填写项目 ID')
    return
  }
  createVisible.value = true
}

function buildRequest(pid: string): EvalRunRequest | null {
  const tasksetVersion = createForm.tasksetVersion.trim()
  const subsetId = createForm.subsetId.trim()
  const modelVersion = createForm.modelVersion.trim()
  const promptVersion = createForm.promptVersion.trim()
  if (!tasksetVersion || !subsetId || !modelVersion || !promptVersion) {
    ElMessage.warning('请填写 tasksetVersion、subsetId、modelVersion、promptVersion')
    return null
  }
  if (!pid) {
    ElMessage.warning('请先填写项目 ID')
    return null
  }

  const body: EvalRunRequest = {
    tasksetVersion,
    subsetId,
    modelVersion,
    promptVersion,
    mode: createForm.mode,
    source: 'EVAL',
  }

  if (createForm.maxSteps.trim()) {
    const value = Number(createForm.maxSteps)
    if (!Number.isInteger(value) || value < 1) {
      ElMessage.warning('maxSteps 必须是大于 0 的整数')
      return null
    }
    body.maxSteps = value
  }
  if (createForm.maxBudget.trim()) {
    const value = Number(createForm.maxBudget)
    if (!Number.isFinite(value) || value < 0) {
      ElMessage.warning('maxBudget 必须是不小于 0 的数字')
      return null
    }
    body.maxBudget = value
  }
  const taskIds = createForm.taskIds
    .split(/[\n,，\s]+/)
    .map((item) => item.trim())
    .filter(Boolean)
  if (taskIds.length > 0) body.taskIds = taskIds

  const profileId = createForm.profileId.trim()
  const profileVersion = createForm.profileVersion.trim()
  if (profileId || profileVersion) {
    if (!profileId || !profileVersion) {
      ElMessage.warning('profileId 与 profileVersion 必须成对填写')
      return null
    }
    const version = Number(profileVersion)
    if (!Number.isInteger(version) || version < 1) {
      ElMessage.warning('profileVersion 必须是大于 0 的整数')
      return null
    }
    body.profileId = profileId
    body.profileVersion = version
  }
  return body
}

async function submitCreate() {
  const pid = projectId.value.trim()
  const body = buildRequest(pid)
  if (!body) return

  creating.value = true
  try {
    const run = await createEvalRun(pid, body)
    ElMessage.success('已创建评测批次')
    createVisible.value = false
    await load()
    await openDetail(run.runId)
  } catch (err) {
    if (noteAuthFailure(err)) {
      errorText.value = toMessage(err)
    } else {
      ElMessage.error(toMessage(err))
    }
  } finally {
    creating.value = false
  }
}

async function openDetail(runId: string) {
  detailVisible.value = true
  detailRunId = runId
  detailRun.value = null
  detailTasks.value = []
  detailReport.value = null
  detailError.value = ''
  reportError.value = ''
  await loadDetail(runId)
}

async function loadDetail(runId: string, silent = false) {
  if (
    silent &&
    (stopped || pollBlocked || detailInFlight || !detailVisible.value || detailRunId !== runId)
  ) {
    return
  }
  const pid = projectId.value.trim()
  const seq = ++detailSeq
  detailRunId = runId
  if (!silent) {
    pollBlocked = false
    detailLoading.value = true
    detailError.value = ''
  }
  detailInFlight = true
  try {
    const run = await withTimeout(getEvalRun(pid, runId))
    if (seq !== detailSeq) return
    detailRun.value = run
    const taskList = await withTimeout(listEvalTasks(pid, runId))
    if (seq !== detailSeq) return
    detailTasks.value = taskList.items ?? []
    detailError.value = ''
    if (isTerminal(run.status)) {
      try {
        const report = await withTimeout(getEvalReport(pid, runId))
        if (seq !== detailSeq) return
        detailReport.value = report
        reportError.value = ''
      } catch (err) {
        if (seq !== detailSeq) return
        noteAuthFailure(err)
        detailReport.value = null
        reportError.value = toMessage(err)
      }
    } else {
      detailReport.value = null
      reportError.value = ''
    }
  } catch (err) {
    if (seq !== detailSeq) return
    noteAuthFailure(err)
    detailError.value = toMessage(err)
  } finally {
    if (seq === detailSeq) {
      detailInFlight = false
      detailLoading.value = false
      if (!pollBlocked) schedulePoll()
    }
  }
}

function retryDetail() {
  if (detailRunId) void loadDetail(detailRunId)
}

function invalidateDetail() {
  detailSeq += 1
  detailInFlight = false
  detailLoading.value = false
  detailRunId = ''
  clearPollTimer()
  schedulePoll()
}

watch(detailVisible, (visible) => {
  if (!visible) invalidateDetail()
})

async function cancelRun(row: EvalRun) {
  try {
    await ElMessageBox.confirm(
      `确定取消评测批次「${row.runId}」吗？已完成的判定结果会保留。`,
      '取消评测批次',
      {
        type: 'warning',
        confirmButtonText: '取消批次',
        cancelButtonText: '返回',
      },
    )
  } catch {
    return
  }

  cancellingId.value = row.runId
  const pid = projectId.value.trim()
  try {
    await cancelEvalRun(pid, row.runId)
    ElMessage.success('已取消评测批次')
    await load()
    if (detailVisible.value && detailRun.value?.runId === row.runId) {
      await loadDetail(row.runId)
    }
  } catch (err) {
    if (noteAuthFailure(err)) {
      errorText.value = toMessage(err)
    } else {
      ElMessage.error(toMessage(err))
    }
  } finally {
    cancellingId.value = ''
  }
}

onMounted(() => {
  stopped = false
  pollBlocked = false
  storeProjectId(projectId.value)
  if (projectId.value) void load()
})

onBeforeUnmount(() => {
  stopped = true
  pollEpoch += 1
  loadSeq += 1
  detailSeq += 1
  listInFlight = false
  detailInFlight = false
  clearPollTimer()
})
</script>

<style scoped>
.evaluation-page {
  max-width: 1400px;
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

.error-bar {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 12px;
}

.error-bar .notice {
  flex: 1;
  margin-bottom: 0;
}

.dialog-tip {
  margin: 0;
  color: #909399;
  font-size: 12px;
}

.detail-card {
  margin-bottom: 14px;
}

.section-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin: 16px 0 8px;
}

.section-label {
  font-weight: 600;
}

.section-sub {
  color: #909399;
  font-size: 12px;
}

.task-ids {
  margin: 8px 0 6px;
  line-height: 1.8;
}

.task-tag {
  margin: 0 6px 6px 0;
}

.report-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  margin: 8px 0 10px;
}

.stat {
  border: 1px solid #ebeef5;
  border-radius: 6px;
  padding: 10px 12px;
  background: #fafafa;
}

.stat-label {
  color: #909399;
  font-size: 12px;
}

.stat-value {
  margin-top: 4px;
  font-size: 16px;
  font-weight: 600;
}

.report-rule {
  margin: 0 0 10px;
  color: #606266;
  font-size: 12px;
}

.distribution {
  line-height: 1.8;
}
</style>
