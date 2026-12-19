<template>
  <div class="m2-list">
    <div class="page-header">
      <div>
        <h2>浏览器会话</h2>
        <div class="subline">
          <span>M2 · 会话与媒体</span>
          <span class="stamp">每 {{ POLL_INTERVAL_MS / 1000 }} 秒自动刷新</span>
          <span v-if="lastLoadedAt" class="stamp">最近刷新 {{ lastLoadedClock }}</span>
        </div>
      </div>
      <div class="header-actions">
        <el-select
          v-model="statusFilter"
          placeholder="全部状态"
          clearable
          class="status-filter"
          @change="reload"
        >
          <el-option
            v-for="option in STATUS_OPTIONS"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
        <el-button :loading="loading" @click="load()">刷新</el-button>
        <SessionToolbar @created="onCreated" />
      </div>
    </div>

    <!-- 没有项目上下文时接口会返 403 project-mismatch，那种报错对使用者毫无指向性，
         所以在发请求之前先拦住，直接告诉他去登录/选项目。 -->
    <el-alert
      v-if="!projectId"
      title="还没选项目"
      type="warning"
      :closable="false"
      show-icon
      class="m2-alert"
    >
      <template #default>
        会话按项目隔离，请先在设置页选一个项目，或重新登录。没有 X-Project-Id 时这个列表永远是空的。
      </template>
    </el-alert>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      :closable="false"
      show-icon
      class="m2-alert"
    />

    <el-alert
      v-if="notice"
      :title="notice"
      type="success"
      :closable="false"
      show-icon
      class="m2-alert"
    />

    <el-table
      v-loading="loading"
      :data="items"
      row-key="sessionId"
      class="session-table"
      :empty-text="emptyText"
      @row-dblclick="openSession"
    >
      <el-table-column label="会话" min-width="150">
        <template #default="{ row }">
          <el-tooltip :content="row.sessionId" placement="top">
            <span class="mono">{{ shortId(row.sessionId) }}</span>
          </el-tooltip>
          <span v-if="row.correlationId" class="corr">{{ row.correlationId }}</span>
        </template>
      </el-table-column>

      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="statusMeta(row.status).tag" size="small" effect="light">
            {{ statusMeta(row.status).label }}
          </el-tag>
        </template>
      </el-table-column>

      <el-table-column label="控制方" width="110">
        <template #default="{ row }">
          <span class="mono">{{ row.control?.holder ?? '—' }}</span>
          <span class="dim">v{{ row.control?.version ?? 0 }}</span>
        </template>
      </el-table-column>

      <el-table-column label="当前页面" min-width="200">
        <template #default="{ row }">
          <el-tooltip v-if="row.currentUrl" :content="row.currentUrl" placement="top">
            <span class="url">{{ row.currentUrl }}</span>
          </el-tooltip>
          <span v-else class="dim">—</span>
        </template>
      </el-table-column>

      <el-table-column label="空闲" width="110">
        <template #default="{ row }">
          <!-- 列表接口不返回该会话自己的 idleTimeoutSeconds，所以这里只能提示"可能被回收"，
               不能断言它一定被回收。600 是 CreateSessionRequest 的默认值，仅作参考刻度。 -->
          <span v-if="row.idleSeconds == null" class="dim">—</span>
          <el-tooltip
            v-else
            :content="`距最后一次活动 ${row.idleSeconds}s；默认阈值为 600s，实际以会话自身的 idleTimeoutSeconds 为准`"
            placement="top"
          >
            <span :class="{ idle: row.idleSeconds >= 600 }">{{ formatIdle(row.idleSeconds) }}</span>
          </el-tooltip>
        </template>
      </el-table-column>

      <el-table-column label="创建时间" width="160">
        <template #default="{ row }">
          <span class="mono">{{ formatTime(row.createdAt) }}</span>
        </template>
      </el-table-column>

      <!-- 不加 fixed="right"：六列合计已经贴近内容区宽度，固定列会浮在「创建时间」上面
           把它压掉半截（1024 宽屏下必然复现）。窄屏靠横向滚动更诚实。 -->
      <el-table-column label="操作" width="150">
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            :disabled="row.status !== 'READY'"
            @click.stop="openSession(row)"
          >
            观看
          </el-button>
          <el-button
            link
            type="danger"
            :disabled="!canStop(row.status)"
            :loading="stoppingId === row.sessionId"
            @click.stop="confirmStop(row)"
          >
            停止
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <div v-if="total > 0" class="pager">
      <el-pagination
        :current-page="page + 1"
        :page-size="size"
        :page-sizes="[10, 20, 50]"
        :total="total"
        layout="total, sizes, prev, pager, next"
        background
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </div>

    <p class="tip">
      列表只做轮询（每 {{ POLL_INTERVAL_MS / 1000 }} 秒一次），不开实时通道：一个列表页挂十条 WS
      只会白占执行器的连接数和 Redis 的票。要看画面点「观看」，那条通道是单独换票建的。
    </p>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getProjectId, setToken, setProjectId } from '@/api/session'
import { isUnauthenticated, listSessions, readableError, stopSession } from './api'
import SessionToolbar from './SessionToolbar.vue'
import type { SessionListItem, SessionResponse, SessionStatus } from '@contracts/types'

/**
 * M2 会话列表（详细设计 §7 的 BrowserListView）。
 *
 * 边界：只看「我这个项目下有哪些会话、它们什么状态」。新建会话、接管控制权
 * 都不在这一版——建会话要选 viewport 和 profileRef，属于 SessionToolbar 的活。
 *
 * 轮询而不是 WS，是详设里写死的：列表页不需要实时帧，开 WS 只会白占执行器连接数。
 */
const POLL_INTERVAL_MS = 10_000

const router = useRouter()

const items = ref<SessionListItem[]>([])
const total = ref(0)
const page = ref(0)
const size = ref(20)
const statusFilter = ref<SessionStatus | ''>('')
const loading = ref(false)
const error = ref('')
const notice = ref('')
const lastLoadedAt = ref<number | null>(null)
const stoppingId = ref('')
const projectId = ref('')

/** 轮询定时器。放模块作用域会跨实例泄漏，所以挂在 setup 里，卸载时清掉。 */
let pollTimer: number | null = null

const STATUS_OPTIONS: Array<{ value: SessionStatus; label: string }> = [
  { value: 'CREATING', label: '启动中' },
  { value: 'READY', label: '可用' },
  { value: 'STOPPING', label: '停止中' },
  { value: 'STOPPED', label: '已停止' },
  { value: 'FAILED', label: '失败' },
]

/**
 * 状态文案。`STOPPED` 用 info 而不是灰色默认值：灰色在 Element Plus 里和"禁用"
 * 视觉上是同一类，而"已停止"是一个正常终态，不是不可用。
 */
const STATUS_META: Record<SessionStatus, { label: string; tag: 'info' | 'success' | 'warning' | 'danger' }> = {
  CREATING: { label: '启动中', tag: 'info' },
  READY: { label: '可用', tag: 'success' },
  STOPPING: { label: '停止中', tag: 'warning' },
  STOPPED: { label: '已停止', tag: 'info' },
  FAILED: { label: '失败', tag: 'danger' },
}

const emptyText = computed(() =>
  statusFilter.value ? '没有该状态的会话' : '还没有浏览器会话',
)

const lastLoadedClock = computed(() =>
  lastLoadedAt.value == null ? '' : formatTime(lastLoadedAt.value).slice(11),
)

function statusMeta(status: SessionStatus): { label: string; tag: 'info' | 'success' | 'warning' | 'danger' } {
  return STATUS_META[status] ?? { label: status ?? '未知', tag: 'info' }
}

function canStop(status: SessionStatus): boolean {
  // 幂等是服务端保证的，但界面上不该鼓励点第二次：STOPPING 已经有人在关了，
  // STOPPED / FAILED 再点只是白发一次请求。
  return status === 'CREATING' || status === 'READY'
}

function shortId(sessionId: string): string {
  return sessionId ? sessionId.slice(0, 8) : '—'
}

function formatTime(ms?: number | null): string {
  if (ms == null) {
    return '—'
  }
  const d = new Date(ms)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

function formatIdle(seconds: number): string {
  if (seconds < 60) {
    return `${seconds}s`
  }
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) {
    return `${minutes}m${String(seconds % 60).padStart(2, '0')}s`
  }
  return `${Math.floor(minutes / 60)}h${String(minutes % 60).padStart(2, '0')}m`
}

/**
 * @param silent true 表示轮询触发的刷新：不显示 loading 骨架、失败不清表。
 *   自动刷新把表格刷成空白，比"数据旧了 10 秒"糟得多。
 */
async function load(silent = false): Promise<void> {
  if (!projectId.value) {
    items.value = []
    total.value = 0
    return
  }
  if (!silent) {
    loading.value = true
    error.value = ''
  }
  try {
    const result = await listSessions({
      status: statusFilter.value,
      page: page.value,
      size: size.value,
    })
    items.value = result.items ?? []
    total.value = result.total ?? 0
    lastLoadedAt.value = Date.now()
    error.value = ''
  } catch (reason) {
    if (isUnauthenticated(reason)) {
      // 守卫只能判断"有没有 token"，过期只能在这里兜。清干净再跳，否则守卫
      // 看到残留 token 又把用户送回这一页，形成来回弹。
      setToken(null)
      setProjectId(null)
      void router.replace({ path: '/login', query: { redirect: '/browsers' } })
      return
    }
    if (!silent) {
      items.value = []
      total.value = 0
      error.value = readableError(reason)
    }
  } finally {
    loading.value = false
  }
}

function reload(): void {
  page.value = 0
  void load()
}

function onPageChange(next: number): void {
  page.value = next - 1
  void load()
}

function onSizeChange(nextSize: number): void {
  size.value = nextSize
  page.value = 0
  void load()
}

/** 参数只取用到的两个字段，让 SessionListItem 和 SessionResponse 都能直接传进来。 */
function openSession(row: { sessionId: string; status: SessionStatus }): void {
  if (row.status !== 'READY') {
    return
  }
  // 画面页自己读 ?sessionId= 和 ?projectId=，所以这里只负责把两个参数带过去，
  // 不通过 props 传——同一条 URL 刷新后还能直接回到这个会话。
  void router.push({
    path: '/browsers',
    query: { sessionId: row.sessionId, projectId: projectId.value || undefined },
  })
}

/**
 * 建完就走：READY 的直接进画面（"建了就是想看"），CREATING 的留在列表——
 * 这时候连过去也只会看到空舞台，反而像"坏了"。列表的 10 秒轮询会把它转成 READY。
 */
function onCreated(session: SessionResponse): void {
  if (session.status === 'READY') {
    openSession(session)
    return
  }
  page.value = 0
  void load(true)
}

async function confirmStop(row: SessionListItem): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `停止后浏览器会关掉，录像按配置保留。会话 ${shortId(row.sessionId)} 之后只能查状态，不能再接着操作。`,
      '停止这个会话？',
      { type: 'warning', confirmButtonText: '停止', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  stoppingId.value = row.sessionId
  notice.value = ''
  try {
    await stopSession(row.sessionId)
    notice.value = `已提交停止：${shortId(row.sessionId)}`
    await load(true)
  } catch (reason) {
    error.value = readableError(reason)
  } finally {
    stoppingId.value = ''
  }
}

/** 后台标签页不刷：既省一次请求，也避免回来时看到一堆过期提示。 */
function onVisibilityChange(): void {
  if (document.visibilityState === 'visible') {
    void load(true)
  }
}

onMounted(() => {
  projectId.value = getProjectId() ?? ''
  void load()
  pollTimer = window.setInterval(() => {
    if (document.visibilityState === 'visible') {
      void load(true)
    }
  }, POLL_INTERVAL_MS)
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onBeforeUnmount(() => {
  if (pollTimer != null) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<style scoped>
.m2-list {
  padding: 4px 2px;
}

.page-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 12px;
}

.page-header h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
}

.subline {
  margin-top: 4px;
  color: #909399;
  font-size: 12px;
}

.stamp + .stamp::before {
  content: ' · ';
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.status-filter {
  width: 130px;
}

.m2-alert {
  margin-bottom: 10px;
}

.session-table {
  border-radius: 6px;
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  color: #303133;
}

.corr {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
}

.dim {
  margin-left: 6px;
  color: #a8abb2;
  font-size: 12px;
}

.url {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: #606266;
  font-size: 12px;
  vertical-align: bottom;
}

.idle {
  color: #e6a23c;
  font-variant-numeric: tabular-nums;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.tip {
  margin: 14px 0 0;
  color: #909399;
  font-size: 12px;
  line-height: 1.7;
}
</style>
