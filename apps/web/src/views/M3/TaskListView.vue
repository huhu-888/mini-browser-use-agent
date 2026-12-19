<template>
  <div class="m3-page task-list-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">任务列表</h1>
        <p class="page-desc">查看当前项目下的全部任务与最近一次运行状态，点击任意一行进入实时详情。</p>
      </div>
      <el-button type="primary" @click="goCreate">新建任务</el-button>
    </div>

    <!-- 筛选 -->
    <div class="filter-bar">
      <el-input
        v-model="keywordInput"
        class="filter-keyword"
        placeholder="按标题 / 目标关键词搜索"
        clearable
        :disabled="loading"
        @keyup.enter="applyFilters"
        @clear="onKeywordClear"
      />
      <el-select
        v-model="statusFilter"
        class="filter-status"
        placeholder="全部状态"
        multiple
        collapse-tags
        collapse-tags-tooltip
        clearable
        :disabled="loading"
        @change="applyFilters"
      >
        <el-option v-for="opt in RUN_STATUS_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
      </el-select>
      <el-button type="primary" :loading="loading" @click="applyFilters">查询</el-button>
      <el-button :disabled="loading" @click="resetFilters">重置</el-button>
    </div>

    <!-- 错误 -->
    <el-alert
      v-if="loadError"
      type="error"
      :closable="false"
      show-icon
      :title="`任务列表加载失败：${loadError}`"
      class="list-alert"
    >
      <template #default>
        <div class="alert-actions">
          <el-button size="small" @click="reload">重试</el-button>
        </div>
      </template>
    </el-alert>

    <!-- 表格 -->
    <el-table
      v-loading="loading"
      :data="tasks"
      class="task-table"
      row-class-name="task-row"
      :empty-text="emptyText"
      @row-click="onRowClick"
    >
      <el-table-column prop="title" label="任务标题" min-width="220" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="task-title">{{ row.title }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="132">
        <template #default="{ row }">
          <RunStatusTag :status="row.status" size="small" />
        </template>
      </el-table-column>
      <el-table-column label="步数" width="96">
        <template #default="{ row }">
          <span class="num-text">{{ formatSteps(row.stepsUsed, row.maxSteps) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="耗时" width="110">
        <template #default="{ row }">
          <span class="num-text">{{ formatDuration(row.durationMs) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="结果摘要" min-width="240" show-overflow-tooltip>
        <template #default="{ row }">
          <span :class="row.resultSummary ? 'result-text' : 'muted-text'">
            {{ row.resultSummary ? truncateText(row.resultSummary, 120) : '—' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column v-if="hasSourceColumn" label="来源" width="96">
        <template #default="{ row }">
          <span class="muted-text">{{ taskSourceLabel(row.source) || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="172">
        <template #default="{ row }">
          <span class="num-text">{{ formatDateTime(row.createdAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <div class="row-actions" @click.stop>
            <el-button size="small" text type="primary" @click="goDetail(row)">详情</el-button>
            <el-button
              v-if="row.status === 'WAITING_CONFIRM'"
              size="small"
              text
              type="warning"
              @click="goApproval(row)"
            >
              去确认
            </el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <!-- 分页 -->
    <div v-if="total > 0" class="pager-wrap">
      <span class="pager-hint">共 {{ total }} 条</span>
      <el-pagination
        :current-page="page + 1"
        :page-size="size"
        :page-sizes="[10, 20, 50]"
        :total="total"
        :disabled="loading"
        layout="total, sizes, prev, pager, next, jumper"
        background
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { RunStatus, TaskSummary } from '@contracts/types'
import { isAbortError } from '@/api/m3/http'
import { listTasks } from '@/api/m3/tasks'
import RunStatusTag from './components/RunStatusTag.vue'
import {
  RUN_STATUS_OPTIONS,
  formatDateTime,
  formatDuration,
  formatSteps,
  taskSourceLabel,
  truncateText,
} from './presentation'
import { apiErrorMessage } from './errorMessages'

const router = useRouter()

const keywordInput = ref('')
const statusFilter = ref<RunStatus[]>([])
const page = ref(0)
const size = ref(20)
const total = ref(0)
const tasks = ref<TaskSummary[]>([])
const loading = ref(false)
const loadError = ref('')
let controller: AbortController | null = null
let loadSeq = 0

const hasSourceColumn = computed(() => tasks.value.some((t) => Boolean(t.source)))

const emptyText = computed(() => {
  if (loading.value) return '加载中…'
  if (keywordInput.value.trim() || statusFilter.value.length > 0) return '没有符合筛选条件的任务'
  return '暂无任务，点击右上角「新建任务」或到首页选择一个案例'
})

async function fetchTasks(): Promise<void> {
  const mySeq = ++loadSeq
  controller?.abort()
  const abort = new AbortController()
  controller = abort
  loading.value = true
  loadError.value = ''
  try {
    const res = await listTasks(
      {
        page: page.value,
        size: size.value,
        statuses: statusFilter.value.slice(),
        keyword: keywordInput.value.trim(),
      },
      abort.signal,
    )
    if (mySeq !== loadSeq) return
    const items = Array.isArray(res?.items) ? res.items : []
    tasks.value = items
    const resTotal = typeof res?.total === 'number' && Number.isFinite(res.total) ? res.total : items.length
    total.value = Math.max(0, resTotal)
  } catch (err) {
    if (isAbortError(err) || mySeq !== loadSeq) return
    loadError.value = apiErrorMessage(err, '任务列表加载失败，请稍后重试')
    tasks.value = []
    total.value = 0
  } finally {
    if (mySeq === loadSeq) loading.value = false
  }
}

function reload(): Promise<void> {
  return fetchTasks()
}

function applyFilters(): void {
  page.value = 0
  void fetchTasks()
}

function onKeywordClear(): void {
  keywordInput.value = ''
  applyFilters()
}

function resetFilters(): void {
  keywordInput.value = ''
  statusFilter.value = []
  page.value = 0
  size.value = 20
  void fetchTasks()
}

function onPageChange(nextOneBased: number): void {
  const next = Math.max(0, nextOneBased - 1)
  if (next === page.value) return
  page.value = next
  void fetchTasks()
}

function onSizeChange(nextSize: number): void {
  size.value = nextSize
  page.value = 0
  void fetchTasks()
}

function onRowClick(row: TaskSummary): void {
  if (!row || !row.taskId) return
  goDetail(row)
}

function goDetail(row: TaskSummary): void {
  void router.push({ name: 'task-detail', params: { id: row.taskId } })
}

function goApproval(row: TaskSummary): void {
  void router.push({ name: 'approval', params: { id: row.taskId } })
}

function goCreate(): void {
  void router.push({ name: 'task-create' })
}

onMounted(() => {
  void fetchTasks()
})
</script>

<style scoped>
.task-list-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.page-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.page-title {
  margin: 0 0 4px;
  font-size: 20px;
  font-weight: 700;
  color: #1f2d3d;
}
.page-desc {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
  color: #909399;
}
.filter-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 12px 14px;
  background: #fafbfc;
  border: 1px solid #eef0f3;
  border-radius: 8px;
}
.filter-keyword {
  width: 260px;
  max-width: 100%;
}
.filter-status {
  width: 240px;
  max-width: 100%;
}
.list-alert {
  margin: 0;
}
.alert-actions {
  margin-top: 6px;
}
.task-table {
  border: 1px solid #ebeef5;
  border-radius: 8px;
  overflow: hidden;
}
.task-table :deep(.task-row) {
  cursor: pointer;
}
.task-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  word-break: break-word;
}
.num-text {
  font-size: 13px;
  color: #606266;
  font-variant-numeric: tabular-nums;
}
.result-text {
  font-size: 13px;
  color: #606266;
}
.muted-text {
  font-size: 13px;
  color: #909399;
}
.row-actions {
  display: flex;
  align-items: center;
  gap: 2px;
}
.pager-wrap {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 2px;
}
.pager-hint {
  font-size: 12px;
  color: #909399;
}
</style>
