<template>
  <div class="evaluation-page">
    <header class="console-heading">
      <div>
        <h1>评测中心</h1>
        <p v-if="runs.length">
          当前列表 {{ runs.length }} 个批次 · {{ runs.filter((row) => isActive(row.status)).length }} 个未结束
        </p>
      </div>
      <div class="console-actions">
        <el-button v-if="!hasProject" @click="goSettings">选择项目</el-button>
        <el-button :disabled="!hasProject" :loading="loading" @click="load()">刷新</el-button>
        <el-button type="primary" :disabled="!hasProject" @click="openCreate">
          <StudioIcon class="plus" name="plus" />
          新建评测
        </el-button>
      </div>
    </header>
    <el-alert
      v-if="!hasProject"
      title="请先在项目设置中选择当前项目，再查看和创建评测批次。"
      type="info"
      :closable="false"
      show-icon
      class="notice"
    />
    <el-alert v-if="errorText" :title="errorText" type="error" :closable="false" show-icon class="notice" />

    <el-table
      class="eval-table"
      :show-header="!compact"
      v-loading="loading"
      :data="runs"
      row-key="runId"
      :empty-text="emptyText"
    >
      <template #empty>
        <div class="empty-state">
          <span class="empty-icon" aria-hidden="true"><StudioIcon name="chart" /></span>
          <p class="empty-title">{{ emptyText }}</p>
          <p v-if="hasProject" class="empty-sub">点击「新建评测」创建第一个评测批次。</p>
        </div>
      </template>
      <template v-if="!compact">
        <el-table-column prop="runId" label="评测批次" min-width="150" show-overflow-tooltip />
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
        <el-table-column label="任务集 / 子集" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.tasksetVersion }} / {{ row.subsetId }}</template>
        </el-table-column>
        <!-- 标签必须留在可视区内：列宽不够时让模型名去省略，不能让「模拟数据」被裁掉 -->
        <el-table-column label="模型 / 提示词" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="model-line">
              <span class="model-text">{{ row.modelVersion }} / {{ row.promptVersion }}</span>
              <el-tag
                v-if="isMockModel(row.modelVersion)"
                type="warning"
                size="small"
                effect="plain"
                class="mock-tag"
              >模拟数据</el-tag>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="进度" width="110">
          <template #default="{ row }">
            <div class="progress-cell">
              <span class="progress-text">{{ row.finishedTasks }} / {{ row.totalTasks }}</span>
              <progress
                v-if="row.totalTasks > 0"
                :value="row.finishedTasks"
                :max="row.totalTasks"
                aria-label="评测任务完成进度"
              />
            </div>
          </template>
        </el-table-column>
        <el-table-column label="登录档案" min-width="112" show-overflow-tooltip>
          <template #default="{ row }">
            {{ profileLabel(row) }}
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
      </template>
      <el-table-column label="操作" :width="compact ? undefined : 146" :fixed="compact ? false : 'right'">
        <template #default="{ row }">
          <div v-if="compact" class="row-summary eval-summary">
            <div class="eval-head">
              <strong class="eval-title">
                {{ row.tasksetVersion }} / {{ row.subsetId }}
                <span class="eval-mode">{{ row.mode === 'formal' ? '正式' : '开发' }}</span>
              </strong>
              <el-tag :type="statusInfo(row.status).type" size="small">{{ statusInfo(row.status).label }}</el-tag>
            </div>
            <div class="eval-progress">
              <span class="eval-progress-text">{{ row.finishedTasks }} / {{ row.totalTasks }} 项完成</span>
              <progress
                v-if="row.totalTasks > 0"
                :value="row.finishedTasks"
                :max="row.totalTasks"
                aria-label="评测任务完成进度"
              />
            </div>
            <div class="eval-meta">
              <span class="meta-item">{{ row.modelVersion }} / {{ row.promptVersion }}</span>
              <span class="meta-item">{{ formatTime(row.createdAt) }}</span>
              <span class="meta-item">{{ profileLabel(row) }}</span>
            </div>
            <div class="eval-batch">
              <span class="batch-label">批次编号</span>
              <code class="batch-id" :title="row.runId">{{ row.runId }}</code>
              <el-button
                class="batch-copy"
                link
                type="primary"
                size="small"
                :aria-label="`复制批次编号 ${row.runId}`"
                @click="copyRunId(row.runId)"
              >
                复制
              </el-button>
            </div>
          </div>
          <div class="row-actions">
            <el-button class="detail-action" link type="primary" @click="openDetail(row.runId)">详情</el-button>
            <el-button
              class="cancel-action"
              link
              type="danger"
              :disabled="!isActive(row.status)"
              :loading="cancellingId === row.runId"
              @click="cancelRun(row)"
            >
              取消
            </el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog class="form-dialog" v-model="createVisible" title="新建评测批次" width="620px" :close-on-click-modal="false">
      <el-form :model="createForm" label-width="110px" @submit.prevent="submitCreate">
        <el-form-item label="任务集版本" required>
          <el-input id="eval-tasksetVersion" v-model="createForm.tasksetVersion" placeholder="例如 miniwob_v1" />
        </el-form-item>
        <el-form-item label="子集 ID" required>
          <el-input id="eval-subsetId" v-model="createForm.subsetId" placeholder="例如 subset_miniwob_20" />
        </el-form-item>
        <el-form-item label="模型版本" required>
          <el-input id="eval-modelVersion" v-model="createForm.modelVersion" placeholder="例如 mock-v1" />
          <el-alert
            v-if="isMockModel(createForm.modelVersion)"
            type="warning"
            :closable="false"
            show-icon
            style="margin-top: 6px"
            title="mock 是模拟模型：不调用真实模型、不打开网页"
            description="跑出来的成功率只用于链路联调，不能当真实成绩使用。要出真数请填写真实模型版本。"
          />
        </el-form-item>
        <el-form-item label="提示词版本" required>
          <el-input id="eval-promptVersion" v-model="createForm.promptVersion" placeholder="例如 prompt-v1" />
        </el-form-item>
        <el-form-item label="评测模式" required>
          <el-select v-model="createForm.mode" style="width: 180px">
            <el-option label="开发评测（dev）" value="dev" />
            <el-option label="正式报告（formal）" value="formal" />
          </el-select>
        </el-form-item>
        <details class="form-options">
          <summary>高级设置<small>{{ scopeLabel }}</small></summary>
          <el-form-item label="步数上限">
            <el-input id="eval-maxSteps" v-model="createForm.maxSteps" placeholder="默认 20" />
          </el-form-item>
          <el-form-item label="预算上限">
            <el-input id="eval-maxBudget" v-model="createForm.maxBudget" placeholder="CNY，例如 10（选填）" />
          </el-form-item>
          <el-form-item label="任务 ID 列表">
            <el-input
              v-model="createForm.taskIds"
              type="textarea"
              :rows="3"
              placeholder="用换行或逗号分隔，留空评测整个子集"
            />
          </el-form-item>
          <el-form-item v-if="availableProfiles.length" label="选择档案">
            <el-select :model-value="chosenProfile" clearable placeholder="匿名或手动填写" @change="chooseProfile">
              <el-option v-for="item in availableProfiles" :key="item.profileId" :value="item.profileId"
                :label="item.name + ' · v' + item.currentVersion" />
            </el-select>
          </el-form-item>
          <el-form-item label="登录档案 ID">
            <el-input id="eval-profileId" v-model="createForm.profileId" placeholder="选填，使用时需同时填写档案版本" />
          </el-form-item>
          <el-form-item label="档案版本">
            <el-input id="eval-profileVersion" v-model="createForm.profileVersion" placeholder="填写当前版本号，例如 1" />
          </el-form-item>
        </details>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">创建并运行</el-button>
      </template>
    </el-dialog>

    <el-dialog class="detail-dialog" v-model="detailVisible" title="评测批次详情" width="1100px" :close-on-click-modal="false">
      <div v-loading="detailLoading">
        <el-alert
          v-if="detailError"
          :title="detailError"
          type="error"
          :closable="false"
          show-icon
          class="notice"
        />
        <template v-if="detailRun">
          <div class="detail-overview">
            <div class="detail-headline">
              <span class="detail-eyebrow">评测批次 ID</span>
              <strong class="detail-runid">{{ detailRun.runId }}</strong>
              <span class="detail-status">
                <span class="sr-only">状态</span>
                <el-tag :type="statusInfo(detailRun.status).type" size="small">
                  {{ statusInfo(detailRun.status).label }}
                </el-tag>
              </span>
            </div>
            <dl class="detail-facts">
              <div class="detail-fact">
                <dt>任务集 / 子集</dt>
                <dd>{{ detailRun.tasksetVersion }} / {{ detailRun.subsetId }}</dd>
              </div>
              <div class="detail-fact">
                <dt>模式</dt>
                <dd>{{ detailRun.mode === 'formal' ? '正式报告' : '开发评测' }}</dd>
              </div>
              <div class="detail-fact">
                <dt>模型 / 提示词</dt>
                <dd>{{ detailRun.modelVersion }} / {{ detailRun.promptVersion }}</dd>
              </div>
              <div class="detail-fact">
                <dt>进度</dt>
                <dd>{{ detailRun.finishedTasks }} / {{ detailRun.totalTasks }}</dd>
              </div>
              <div class="detail-fact">
                <dt>登录档案</dt>
                <dd>{{ profileLabel(detailRun) }}</dd>
              </div>
              <div class="detail-fact">
                <dt>预算 / 步数</dt>
                <dd>{{ detailRun.maxBudget ?? '-' }} CNY / {{ detailRun.maxSteps ?? '-' }} 步</dd>
              </div>
              <div class="detail-fact">
                <dt>创建时间</dt>
                <dd>{{ formatTime(detailRun.createdAt) }}</dd>
              </div>
              <div class="detail-fact">
                <dt>开始时间</dt>
                <dd>{{ formatTime(detailRun.startedAt) }}</dd>
              </div>
              <div class="detail-fact">
                <dt>结束时间</dt>
                <dd>{{ formatTime(detailRun.finishedAt) }}</dd>
              </div>
            </dl>
          </div>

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
          <div class="task-table-wrap">
            <el-table :data="detailTasks" row-key="taskId" size="small" max-height="280">
              <el-table-column prop="taskId" label="任务 ID" min-width="160" show-overflow-tooltip />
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
              <el-table-column prop="m3RunId" label="任务运行 ID" min-width="180" show-overflow-tooltip />
            </el-table>
          </div>

          <template v-if="isTerminal(detailRun.status)">
            <div class="section-head">
              <span class="section-label">评测报告</span>
              <span class="section-sub">仅统计已判定任务</span>
            </div>
            <el-alert
              v-if="reportError"
              :title="reportError"
              type="error"
              :closable="false"
              show-icon
              class="notice"
            />
            <template v-if="detailReport">
              <el-alert
                v-if="detailIsMock"
                type="warning"
                :closable="false"
                show-icon
                class="notice"
                title="本批次使用模拟模型（mock），未调用真实模型、未打开网页"
                description="下面的成功率由造数逻辑算出，只用于验证评测链路，不代表产品真实能力，不能作为成绩引用。"
              />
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
                  <div class="stat-value">
                    {{ detailReport.p50LatencyMs ?? '-' }} / {{ detailReport.p95LatencyMs ?? '-' }}
                  </div>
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
import StudioIcon from '@/components/StudioIcon.vue'
import { useCompactTable } from '@/composables/useCompactTable'

import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { ProfileMeta, EvalReport, EvalRun, EvalRunRequest, EvalTaskResult } from '@contracts/types'
import { getProjectId } from '@/api/session'
import {
  listProfiles,
  cancelEvalRun,
  createEvalRun,
  getEvalReport,
  getEvalRun,
  listEvalRuns,
  listEvalTasks,
} from './api'

type TagType = 'primary' | 'info' | 'success' | 'warning' | 'danger'

const RUN_STATUS_META: Record<EvalRun['status'], { label: string; type: TagType }> = {
  QUEUED: { label: '排队中', type: 'info' },
  RUNNING: { label: '运行中', type: 'primary' },
  SUCCEEDED: { label: '已成功', type: 'success' },
  FAILED: { label: '批次失败', type: 'danger' },
  CANCELLED: { label: '已取消', type: 'info' },
}

const TASK_STATUS_META: Record<EvalTaskResult['status'], { label: string; type: TagType }> = {
  QUEUED: { label: '排队中', type: 'info' },
  RUNNING: { label: '运行中', type: 'primary' },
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

const router = useRouter()
const projectId = ref((getProjectId() ?? '').trim())
const hasProject = computed(() => projectId.value.trim().length > 0)
const runs = ref<EvalRun[]>([])
const loading = ref(false)
const errorText = ref('')
const emptyText = computed(() => (hasProject.value ? '暂无评测批次' : '请先在项目设置中选择项目'))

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

const successCount = computed(
  () => detailReport.value?.failureDistribution.find((item) => item.failureCategory === 'NONE')?.count ?? 0,
)

function isActive(status: EvalRun['status']): boolean {
  return status === 'QUEUED' || status === 'RUNNING'
}

function isTerminal(status: EvalRun['status']): boolean {
  return status === 'SUCCEEDED' || status === 'FAILED' || status === 'CANCELLED'
}

/**
 * 是否为模拟模型（mock-v1 一类）。
 *
 * <p>mock 走的是 EvalWorker 的确定性造数：不建浏览器会话、不调真实模型、不打开网页，
 * 只用来把列表/报告/取消/成本口径联调通。它的「成功率」是 hashCode 取模算出来的，
 * 与真实能力无关。界面上必须标出来，否则会被当成真实成绩引用。
 */
function isMockModel(modelVersion: string | null | undefined): boolean {
  return /mock/i.test(modelVersion ?? '')
}

const detailIsMock = computed(() => isMockModel(detailRun.value?.modelVersion))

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

function schedulePoll() {
  if (pollTimer != null) {
    window.clearTimeout(pollTimer)
    pollTimer = undefined
  }
  if (!hasProject.value || !runs.value.some((run) => isActive(run.status))) return
  pollTimer = window.setTimeout(() => {
    pollTimer = undefined
    void load(true)
    if (detailVisible.value && detailRun.value && isActive(detailRun.value.status)) {
      void loadDetail(detailRun.value.runId, true)
    }
  }, 2000)
}

async function load(silent = false) {
  const pid = projectId.value.trim()
  errorText.value = ''
  const seq = ++loadSeq

  if (!pid) {
    runs.value = []
    loading.value = false
    return
  }

  if (!silent) loading.value = true
  try {
    const res = await listEvalRuns()
    if (seq !== loadSeq) return
    runs.value = res.items ?? []
  } catch (err) {
    if (seq !== loadSeq) return
    if (!silent) errorText.value = toMessage(err)
  } finally {
    if (seq === loadSeq) {
      loading.value = false
      schedulePoll()
    }
  }
}

function goSettings() {
  void router.push('/settings')
}

const availableProfiles = ref<ProfileMeta[]>([])
const chosenProfile = computed(() => availableProfiles.value.find(item =>
  item.profileId === createForm.profileId && String(item.currentVersion) === createForm.profileVersion)?.profileId)
const taskIds = computed(() => createForm.taskIds.split(/[\n,，\s]+/).filter(Boolean))
const scopeLabel = computed(() => [
  createForm.maxBudget.trim() ? '预算 ¥' + createForm.maxBudget.trim() : '默认预算',
  taskIds.value.length ? taskIds.value.length + ' 个指定任务' : '整个子集',
  createForm.profileId.trim() ? '已指定档案' : '匿名',
].join(' · '))

function chooseProfile(id: string) {
  const item = availableProfiles.value.find(item => item.profileId === id)
  createForm.profileId = item?.profileId ?? ''
  createForm.profileVersion = item ? String(item.currentVersion) : ''
}

function fieldError(field: string, message: string) {
  const input = document.getElementById('eval-' + field)
  const section = input?.closest('details')
  if (section) section.open = true
  ElMessage.warning(message)
  void nextTick(() => {
    input?.focus()
    input?.scrollIntoView({ block: 'center' })
  })
  return null
}

function openCreate() {
  if (!hasProject.value) {
    ElMessage.warning('请先在项目设置中选择当前项目')
    return
  }
  createVisible.value = true
  availableProfiles.value = []
  const project = getProjectId()
  void listProfiles().then(res => {
    if (getProjectId() === project) availableProfiles.value = res.items ?? []
  }).catch(() => { /* 保留手动输入，档案列表不可用时仍能匿名评测。 */ })
}

function buildRequest(): EvalRunRequest | null {
  const tasksetVersion = createForm.tasksetVersion.trim()
  const subsetId = createForm.subsetId.trim()
  const modelVersion = createForm.modelVersion.trim()
  const promptVersion = createForm.promptVersion.trim()
  if (!tasksetVersion || !subsetId || !modelVersion || !promptVersion) {
    const missing = !tasksetVersion ? 'tasksetVersion' : !subsetId ? 'subsetId' : !modelVersion ? 'modelVersion' : 'promptVersion'
    return fieldError(missing, '请填写任务集版本、子集 ID、模型版本和提示词版本')
  }
  if (!hasProject.value) {
    ElMessage.warning('请先在项目设置中选择当前项目')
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
      return fieldError('maxSteps', '步数上限必须是大于 0 的整数')
    }
    body.maxSteps = value
  }
  if (createForm.maxBudget.trim()) {
    const value = Number(createForm.maxBudget)
    if (!Number.isFinite(value) || value < 0) {
      return fieldError('maxBudget', '预算上限必须是不小于 0 的数字')
    }
    body.maxBudget = value
  }
  if (taskIds.value.length > 0) body.taskIds = taskIds.value

  const profileId = createForm.profileId.trim()
  const profileVersion = createForm.profileVersion.trim()
  if (profileId || profileVersion) {
    if (!profileId || !profileVersion) {
      return fieldError(profileId ? 'profileVersion' : 'profileId', '请同时填写登录档案 ID 和档案版本')
    }
    const version = Number(profileVersion)
    if (!Number.isInteger(version) || version < 1) {
      return fieldError('profileVersion', '档案版本必须是大于 0 的整数')
    }
    body.profileId = profileId
    body.profileVersion = version
  }
  return body
}

async function submitCreate() {
  if (creating.value) return
  const body = buildRequest()
  if (!body) return

  creating.value = true
  try {
    const run = await createEvalRun(body)
    ElMessage.success('已创建评测批次')
    createVisible.value = false
    await load()
    await openDetail(run.runId)
  } catch (err) {
    ElMessage.error(toMessage(err))
  } finally {
    creating.value = false
  }
}

function fallbackCopy(text: string) {
  const area = document.createElement('textarea')
  area.value = text
  area.setAttribute('readonly', 'true')
  area.style.position = 'fixed'
  area.style.top = '-1000px'
  area.style.opacity = '0'
  document.body.appendChild(area)
  area.select()
  const copied = document.execCommand('copy')
  document.body.removeChild(area)
  if (!copied) {
    throw new Error('copy failed')
  }
}

async function copyRunId(runId: string) {
  if (!runId) return
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(runId)
    } else {
      fallbackCopy(runId)
    }
    ElMessage.success('批次编号已复制')
  } catch {
    try {
      fallbackCopy(runId)
      ElMessage.success('批次编号已复制')
    } catch {
      ElMessage.error('复制失败，请手动选择批次编号复制')
    }
  }
}

async function openDetail(runId: string) {
  detailVisible.value = true
  detailRun.value = null
  detailTasks.value = []
  detailReport.value = null
  detailError.value = ''
  reportError.value = ''
  await loadDetail(runId)
}

async function loadDetail(runId: string, silent = false) {
  const seq = ++detailSeq
  if (!silent) detailLoading.value = true
  if (!silent) detailError.value = ''
  try {
    const run = await getEvalRun(runId)
    if (seq !== detailSeq) return
    detailRun.value = run
    const taskList = await listEvalTasks(runId)
    if (seq !== detailSeq) return
    detailTasks.value = taskList.items ?? []
    if (isTerminal(run.status)) {
      try {
        const report = await getEvalReport(runId)
        if (seq !== detailSeq) return
        detailReport.value = report
        reportError.value = ''
      } catch (err) {
        if (seq !== detailSeq) return
        detailReport.value = null
        reportError.value = toMessage(err)
      }
    } else {
      detailReport.value = null
      reportError.value = ''
    }
  } catch (err) {
    if (seq !== detailSeq || silent) return
    detailError.value = toMessage(err)
  } finally {
    if (seq === detailSeq) detailLoading.value = false
  }
}

async function cancelRun(row: EvalRun) {
  try {
    await ElMessageBox.confirm(
      `确定取消评测批次「${row.runId}」吗？已完成的判定结果会保留。`,
      '取消评测批次',
      {
        type: 'warning',
        confirmButtonText: '取消批次',
        confirmButtonType: 'danger',
        autofocus: false,
        cancelButtonText: '返回',
      },
    )
  } catch {
    return
  }

  cancellingId.value = row.runId
  try {
    await cancelEvalRun(row.runId)
    ElMessage.success('已取消评测批次')
    await load()
    if (detailVisible.value && detailRun.value?.runId === row.runId) {
      await loadDetail(row.runId)
    }
  } catch (err) {
    ElMessage.error(toMessage(err))
  } finally {
    cancellingId.value = ''
  }
}

onMounted(() => {
  projectId.value = (getProjectId() ?? '').trim()
  if (projectId.value) void load()
})

onBeforeUnmount(() => {
  if (pollTimer != null) window.clearTimeout(pollTimer)
})
const compact = useCompactTable(1480)
</script>

<style scoped>
.evaluation-page {
  max-width: 1400px;
  margin: 0 auto;
}

.muted {
  color: var(--muted);
}

.notice {
  margin-bottom: 12px;
}

/* mock 标识：贴在模型版本号后面，不能抢正文的视觉重量；
   列宽不够时由模型名省略，标签本身不参与收缩 */
.mock-tag {
  flex: none;
  margin-left: 6px;
  vertical-align: middle;
}

.model-line {
  display: flex;
  align-items: center;
  min-width: 0;
}

.model-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dialog-tip {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  margin: -1px;
  padding: 0;
  overflow: hidden;
  clip: rect(0 0 0 0);
  clip-path: inset(50%);
  white-space: nowrap;
  border: 0;
}

/* ── 批次列表：紧凑摘要 ─────────────────────────────── */
.eval-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 10px;
  min-width: 0;
}

.eval-title {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 8px;
  min-width: 0;
  color: var(--ink);
  font-size: 17px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: -0.01em;
  overflow-wrap: anywhere;
}

.eval-mode {
  display: inline-flex;
  align-items: center;
  min-height: 22px;
  padding: 1px 8px;
  border-radius: var(--radius-pill);
  background: var(--soft);
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
  line-height: 1.3;
  letter-spacing: 0;
  white-space: nowrap;
}

.eval-head .el-tag {
  flex: none;
}

.eval-progress {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
}

.eval-progress-text {
  color: var(--muted);
  font-size: 13px;
  line-height: 1.5;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.eval-progress progress {
  flex: 1 1 120px;
  width: auto;
  max-width: 340px;
  margin: 0;
}

.eval-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.5;
}

.eval-meta .meta-item {
  min-width: 0;
  overflow-wrap: anywhere;
}

.eval-table :deep(.el-table__empty-text) {
  width: auto;
  max-width: 100%;
  line-height: 1.5;
}

.eval-table .row-actions {
  padding-top: 2px;
}

.progress-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.progress-text {
  font-variant-numeric: tabular-nums;
}

progress {
  display: block;
  width: min(100%, 380px);
  height: 4px;
  appearance: none;
  -webkit-appearance: none;
  accent-color: var(--action);
  border: none;
  background: var(--soft);
  border-radius: var(--radius-pill);
  overflow: hidden;
  margin: 0;
}

progress::-webkit-progress-bar {
  background: var(--soft);
  border-radius: var(--radius-pill);
}

progress::-webkit-progress-value {
  background: var(--action);
  border-radius: var(--radius-pill);
  transition: width 0.3s var(--ease-out);
}

progress::-moz-progress-bar {
  background: var(--action);
  border-radius: var(--radius-pill);
}

.row-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 2px 4px;
}

.row-actions .el-button {
  margin-left: 0;
}

.row-actions .el-button.is-link {
  padding-inline: 8px;
}

/* 行内操作：详情保持强调蓝；取消恢复危险语义，禁用时用中灰保证可读 */
.evaluation-page .row-actions .detail-action {
  color: var(--action-text);
}

.evaluation-page .row-actions .cancel-action {
  color: var(--el-color-danger);
}

.evaluation-page .row-actions .cancel-action:not(.is-disabled):hover,
.evaluation-page .row-actions .cancel-action:not(.is-disabled):focus-visible {
  color: var(--el-color-danger);
  background: color-mix(in srgb, var(--el-color-danger) 8%, transparent);
}

.evaluation-page .row-actions .cancel-action.is-disabled {
  color: var(--muted);
  opacity: 1;
}

/* ── 空态 ─────────────────────────────────────────── */
.empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 40px 16px 44px;
  line-height: 1.5;
  white-space: normal;
}

.empty-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 48px;
  height: 48px;
  margin-bottom: 6px;
  border-radius: 50%;
  background: var(--soft);
  color: var(--dim);
}

.empty-icon :deep(.studio-icon) {
  width: 22px;
  height: 22px;
}

.empty-title {
  margin: 0;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}

.empty-sub {
  margin: 0;
  color: var(--muted);
  font-size: 12.5px;
  font-weight: 400;
}

/* ── 批次详情 ─────────────────────────────────────── */
.detail-overview {
  margin-bottom: 16px;
  padding-bottom: 16px;
  border-bottom: 1px solid var(--line);
}

.detail-headline {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 12px;
  margin-bottom: 14px;
}

.detail-eyebrow {
  flex: 0 0 100%;
  color: var(--muted);
  font-size: 12px;
  font-weight: 500;
  letter-spacing: 0.02em;
  line-height: 1.4;
}

.detail-runid {
  min-width: 0;
  color: var(--ink);
  font-family: var(--mono);
  font-size: 17px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: -0.01em;
  overflow-wrap: anywhere;
  user-select: all;
}

.detail-status {
  display: inline-flex;
  flex: none;
}

.detail-facts {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px 24px;
  margin: 0;
}

.detail-fact {
  display: grid;
  gap: 2px;
  min-width: 0;
}

.detail-fact dt {
  color: var(--muted);
  font-size: 12px;
  font-weight: 500;
  letter-spacing: 0.02em;
  line-height: 1.4;
}

.detail-fact dd {
  margin: 0;
  color: var(--ink);
  font-size: 13.5px;
  font-weight: 500;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.section-head {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 10px;
  margin: 18px 0 10px;
}

.section-label {
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
  letter-spacing: -0.01em;
}

.section-sub {
  color: var(--muted);
  font-size: 13px;
}

.task-ids {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin: 10px 0 4px;
  line-height: 1.6;
}

.task-ids .section-label {
  flex: none;
  color: var(--muted);
  font-size: 12.5px;
  font-weight: 500;
  letter-spacing: 0;
}

.task-tag {
  margin: 0;
  max-width: 100%;
  height: auto;
  white-space: normal;
}

.task-tag :deep(.el-tag__content) {
  white-space: normal;
  overflow-wrap: anywhere;
  word-break: break-word;
  line-height: 1.5;
}

.task-table-wrap {
  margin-top: 2px;
  border: 1px solid var(--line);
  border-radius: 14px;
  overflow: hidden;
  background: var(--paper);
}

.task-table-wrap :deep(.el-table) {
  --el-table-bg-color: var(--paper);
  --el-table-tr-bg-color: var(--paper);
  --el-table-header-bg-color: var(--paper);
  --el-table-row-hover-bg-color: var(--soft);
  --el-table-border-color: var(--line);
  --el-table-text-color: var(--ink);
  --el-table-header-text-color: var(--muted);
  background: transparent;
  color: var(--ink);
}

.report-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
  margin: 10px 0 12px;
}

.stat {
  min-width: 0;
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: 14px;
  background: var(--alt);
}

.stat-label {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.45;
}

.stat-value {
  margin-top: 5px;
  color: var(--ink);
  font-size: 20px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.report-rule {
  margin: 0 0 10px;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.distribution {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  line-height: 1.7;
}

.plus {
  width: 17px;
  margin-right: 5px;
}

/* 批次编号常显：单行省略，完整值保留在 DOM / title 中，可一键复制 */
.eval-batch {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  max-width: 100%;
  color: var(--muted);
  font-size: 12.5px;
  line-height: 1.5;
}

.batch-label {
  flex: none;
  white-space: nowrap;
}

.batch-id {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--mono);
  font-size: 12.5px;
  color: var(--muted);
  user-select: all;
}

.evaluation-page .eval-batch .batch-copy {
  flex: none;
  margin-left: 0;
  padding-inline: 6px;
  color: var(--action-text);
}

.evaluation-page .eval-batch .batch-copy:hover,
.evaluation-page .eval-batch .batch-copy:focus-visible {
  color: var(--action-text);
  background: var(--soft);
}

@media (max-width: 820px) {
  .evaluation-page .eval-table .row-actions {
    gap: 4px 8px;
    padding-top: 4px;
  }

  .evaluation-page .eval-table .row-actions :deep(.el-button) {
    min-height: 44px;
  }

  .evaluation-page .eval-table .row-actions :deep(.el-button.is-link) {
    padding-inline: 12px;
  }

  .evaluation-page .eval-batch .batch-copy {
    min-height: 44px;
    padding-inline: 10px;
  }
}

@media (max-width: 760px) {
  .console-heading {
    gap: 12px;
  }

  .console-actions {
    gap: 6px;
  }

  .console-actions .el-button {
    padding: 0 9px;
  }
}

@media (max-width: 700px) {
  .detail-facts {
    grid-template-columns: 1fr;
    gap: 10px;
  }

  .detail-headline {
    margin-bottom: 12px;
  }

  .detail-runid {
    font-size: 15px;
  }

  .section-head {
    margin-top: 16px;
  }

  .empty-state {
    padding: 32px 12px 36px;
  }
}

@media (max-width: 540px) {
  .report-grid {
    grid-template-columns: repeat(auto-fit, minmax(128px, 1fr));
    gap: 8px;
  }

  .stat {
    padding: 12px;
  }

  .stat-value {
    font-size: 18px;
  }
}

@media (prefers-reduced-motion: reduce) {
  progress::-webkit-progress-value {
    transition: none;
  }
}
</style>
