<template>
  <aside :key="row.taskId" class="preview" aria-label="任务预览">
    <div class="preview-title preview-head">
      <div class="preview-heading"><RunStatusTag :status="status" /><h2>{{ task?.title || row.title }}</h2></div>
      <el-button class="collapse-btn" text :icon="Fold" aria-label="收起任务预览" title="收起任务预览" @click="$emit('collapse')" />
    </div>
    <div v-if="task" class="goal-block">
      <p class="goal" :class="{ clamped: longGoal && !showGoal }">{{ task.goal }}</p>
      <button v-if="longGoal" type="button" class="goal-toggle" :aria-expanded="showGoal" @click="showGoal = !showGoal">
        {{ showGoal ? '收起目标' : '查看完整目标' }}
      </button>
    </div>
    <el-skeleton v-if="loading && !task" :rows="3" animated />
    <el-alert v-if="error" type="warning" :title="error" :closable="false">
      <el-button link type="primary" @click="emit('refresh')">刷新预览</el-button>
    </el-alert>
    <template v-if="run">
      <div v-if="loading && !shot" class="shot-skeleton" aria-label="正在加载预览图">
        <el-skeleton animated><template #template><el-skeleton-item variant="rect" /></template></el-skeleton>
      </div>
      <section v-else-if="shot" class="recent">
        <EvidenceScreenshot :preview-url="task?.startUrl || ''" :key="run.runId + ':' + shot.seq"
          :run-id="run.runId" :seq="shot.seq" :content-path="shot.contentPath" :width="shot.width"
          :height="shot.height" :file-name="shot.fileName" :ts="shot.ts" label="最近截图" />
      </section>
      <div v-else-if="!loading && !error" class="no-shot">
        本次运行暂无截图
        <el-button link type="primary" @click="emit('refresh')">刷新预览</el-button>
      </div>
      <StepBudget class="progress" title="最近步骤" :used="run.stepsUsed" :max="run.maxSteps" />
      <StepList :events="events" :limit="3" :status="status" :shots="shots" />
      <p v-if="message" class="note" :class="status">{{ message }}</p>
    </template>
    <div class="preview-actions">
      <span class="duration" v-if="(run?.durationMs ?? row.durationMs) != null">
        <el-icon><Clock /></el-icon>
        已用 {{ formatDuration(run?.durationMs ?? row.durationMs) }}
      </span>
      <el-button v-if="run?.status === 'RUNNING'" :loading="pending.takeover" @click="takeControl">
        <StudioIcon name="cursor" />
        接管浏览器
      </el-button>
      <el-button v-if="status === 'WAITING_CONFIRM'" @click="open(false)">任务详情</el-button>
      <el-button type="primary" @click="open(status === 'WAITING_CONFIRM')">
        {{ nextAction }}
        <StudioIcon name="arrow" />
      </el-button>
    </div>
  </aside>
</template>
<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useRunActions } from '@/composables/m3/useRunActions'
import StudioIcon from '@/components/StudioIcon.vue'
import { Clock, Fold } from '@element-plus/icons-vue'
import type { TaskDetail, TaskEvent, TaskSummary, RunArtifact } from '@contracts/types'
import { getTask } from '@/api/m3/tasks'
import { readScreenshots } from '@/api/m3/artifacts'
import { fetchAllRunEvents } from '@/api/m3/runs'
import { apiErrorMessage, actionErrorFeedback } from '../errorMessages'
import { formatDuration, payloadString } from '../presentation'
import EvidenceScreenshot from './EvidenceScreenshot.vue'
import RunStatusTag from './RunStatusTag.vue'
import StepBudget from './StepBudget.vue'
import StepList from './StepList.vue'
const props = defineProps<{ row: TaskSummary }>()
const emit = defineEmits<{ collapse: []; refresh: [] }>()
const router = useRouter()
const { pending, takeover } = useRunActions()
const task = ref<TaskDetail | null>(null), run = computed(() => task.value?.currentRun)
const status = computed(() => run.value?.status ?? props.row.status)
const shots = ref<RunArtifact[]>([]), shot = computed(() => shots.value[shots.value.length - 1])
const showGoal = ref(false)
const longGoal = computed(() => !!task.value && (task.value.goal.length > 100 || task.value.goal.split('\n').length > 3))
const events = ref<TaskEvent[]>([]), loading = ref(false), error = ref('')
const message = computed(() => {
  if (status.value === 'WAITING_CONFIRM') {
    const ev = [...events.value].reverse().find((e) => e.type === 'confirm.request' || e.type === 'confirm.resolved')
    return ev?.type === 'confirm.request' ? payloadString(ev, 'question') : ''
  }
  return run.value?.errorMessage || props.row.resultSummary
})
const nextAction = computed(() => {
  switch (status.value) {
    case 'WAITING_CONFIRM': return '去确认'
    case 'WAITING_HUMAN': return '继续操作'
    case 'RUNNING': return '查看运行'
    case 'SUCCEEDED': return '查看结果'
    case 'WAITING_CONFIG': return '处理配置'
    case 'FAILED': return '查看原因'
    default: return '任务详情'
  }
})
function open(approval: boolean) {
  void router.push({ name: approval ? 'approval' : 'task-detail', params: { id: props.row.taskId } })
}
async function takeControl() {
  const current = run.value
  if (!current || current.status !== 'RUNNING' || pending.takeover) return
  const location = router.currentRoute.value
  try {
    await takeover(current.runId)
    if (router.currentRoute.value === location) {
      await router.push({ name: 'task-detail', params: { id: current.taskId } })
    }
  } catch (err) {
    const feedback = actionErrorFeedback(err, '接管失败', { notFoundFallback: '任务不存在或已被删除', refreshHint: '正在刷新列表，请确认任务状态后重试。' })
    ElMessage.warning(feedback.message)
    if (feedback.refresh) emit('refresh')
  }
}
async function latestShot(id: string, signal: AbortSignal) {
  const items = await readScreenshots(id, signal, { preview: true })
  if (!signal.aborted) shots.value = items
}
// 仅在选中或手动刷新时获取预览。
watch(() => props.row, async (row, _, onCleanup) => {
    const controller = new AbortController()
    const { signal } = controller
    onCleanup(() => controller.abort())
    task.value = null
    events.value = []
    shots.value = []
    showGoal.value = false
    error.value = ''
    loading.value = true
    try {
      const result = await getTask(row.taskId, undefined, signal)
      if (signal.aborted) return
      task.value = result
      const id = result.currentRun?.runId
      if (!id) return
      const [history, picture] = await Promise.allSettled([fetchAllRunEvents(id, signal), latestShot(id, signal)])
      if (signal.aborted) return
      if (history.status === 'fulfilled') events.value = history.value
      if (history.status === 'rejected' || picture.status === 'rejected')
        error.value = '部分预览不可用，可打开详情重试'
    } catch (e) { if (!signal.aborted) error.value = apiErrorMessage(e, '预览加载失败') } finally { if (!signal.aborted) loading.value = false }
  }, { immediate: true })
</script>
<style scoped>
.preview { --preview-pad-x: clamp(24px, 3vw, 56px); display: flex; flex-direction: column; min-width: 0;
  padding: clamp(26px, 3.4vh, 44px) var(--preview-pad-x) 0; overflow: auto; background: var(--paper); container-type: inline-size; scrollbar-width: thin;
  scrollbar-color: color-mix(in srgb, var(--muted) 30%, transparent) transparent; }
.preview > * { flex-shrink: 0; }
.preview-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin: 0 0 18px; }
.preview-heading { display: flex; flex-direction: column; align-items: flex-start; flex: 1; gap: 10px; min-width: 0; }
.preview-heading .status-tag { flex: none; font-size: 12px; font-weight: 600; }
.preview-title h2 { margin: 0; color: var(--ink); font-size: clamp(24px, 2.05vw, 32px); font-weight: 650; line-height: 1.2; letter-spacing: -0.03em;
  overflow-wrap: anywhere; text-wrap: balance; }
.collapse-btn.el-button { flex: none; width: 36px; height: 36px; min-height: 36px; margin: 0; padding: 0; border-radius: var(--radius-pill);
  background: var(--soft); color: var(--muted); box-shadow: none; }
.collapse-btn.el-button:hover { background: var(--hover); color: var(--ink); }
.collapse-btn :deep(.el-icon) { font-size: 16px; }
.goal-block { margin: 0 0 22px; }
.goal { max-width: 72ch; margin: 0; color: var(--muted); font-size: 14.5px; line-height: 1.72; letter-spacing: -0.005em; white-space: pre-line;
  overflow-wrap: anywhere; }
.goal.clamped { display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
.goal-toggle { margin: 4px 0 0; padding: 6px 0; border: 0; background: none; color: var(--action-text); font: inherit; font-size: 13px; font-weight: 550;
  cursor: pointer; }
.goal-toggle:hover { text-decoration: underline; text-underline-offset: 3px; }
.recent { margin: 0 0 20px; }
.recent :deep(.evidence-shot) { margin-block: 0; border-radius: 18px; }
.no-shot { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 8px; min-height: 132px; margin: 0 0 20px; padding: 16px;
  border: 1px dashed var(--line-strong, var(--line)); border-radius: 18px; background: var(--alt); color: var(--muted); font-size: 13.5px;
  text-align: center; }
.no-shot .el-button { margin: 0; min-height: 32px; padding: 0 8px; font-size: 13px; }
.shot-skeleton { margin: 0 0 20px; }
.shot-skeleton :deep(.el-skeleton__item) { width: 100%; aspect-ratio: 16 / 9; max-height: 46dvh; border-radius: 18px; }
.preview :deep(.el-alert) { margin: 0 0 14px; border-radius: 14px; }
.preview > .el-skeleton { margin-bottom: 16px; }
.preview .progress { margin-top: 18px; padding-top: 18px; border-top: 1px solid var(--line); font-size: 14px; }
.preview :deep(.step-row) { padding-block: 12px; gap: 12px; }
.preview :deep(.bar) { width: 72px; }
.note { margin: 12px 0 0; padding: 12px 14px; border: 1px solid var(--line); border-radius: 14px; background: var(--alt); color: var(--ink); font-size: 13px;
  line-height: 1.62; white-space: pre-line; overflow-wrap: anywhere; }
.note.WAITING_CONFIRM { border-color: color-mix(in srgb, var(--el-color-warning) 20%, transparent);
  background: color-mix(in srgb, var(--el-color-warning) 8%, var(--paper)); color: color-mix(in srgb, var(--el-color-warning) 72%, var(--ink)); }
.note.FAILED { border-color: color-mix(in srgb, var(--el-color-danger) 18%, transparent);
  background: color-mix(in srgb, var(--el-color-danger) 6%, var(--paper)); color: var(--el-color-danger); }
.preview-actions { position: sticky; bottom: 0; z-index: 2; display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px;
  margin: auto calc(var(--preview-pad-x) * -1) 0; padding: 16px var(--preview-pad-x) 18px; border-top: 1px solid var(--line);
  background: color-mix(in srgb, var(--paper) 90%, transparent); -webkit-backdrop-filter: saturate(150%) blur(16px);
  backdrop-filter: saturate(150%) blur(16px); }
@supports not ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px))) { .preview-actions { background: var(--paper); } }
.preview-actions::before { content: ''; position: absolute; bottom: 100%; left: 0; right: 0; height: 14px; pointer-events: none;
  background: linear-gradient(transparent, color-mix(in srgb, var(--paper) 82%, transparent)); }
.duration { display: inline-flex; align-items: center; gap: 6px; margin-right: auto; color: var(--muted); font-size: 12.5px;
  font-variant-numeric: tabular-nums; }
.duration .el-icon { font-size: 14px; }
.preview-actions .el-button { margin: 0; min-height: 42px; padding: 0 18px; font-size: 13.5px; }
.preview-actions .studio-icon { width: 16px; height: 16px; margin-right: 6px; }
.preview-actions .el-button--primary .studio-icon { margin: 0 0 0 6px; }
@media (max-height: 790px) {
  .preview { padding-top: 20px; }
  .preview-head { margin-bottom: 12px; }
  .goal-block { margin-bottom: 14px; }
  .recent, .no-shot, .shot-skeleton { margin-bottom: 14px; }
  .preview .progress { margin-top: 14px; padding-top: 14px; }
  .preview-actions { padding-block: 10px 12px; }
  .preview-actions .el-button { min-height: 38px; }
}
@media (max-width: 1080px) {
  .preview { --preview-pad-x: 22px; }
  .preview-actions .el-button { padding-inline: 12px; }
}
@container (width < 500px) {
  .preview-title h2 { font-size: 23px; }
  .preview-actions .el-button { padding-inline: 12px; font-size: 13px; }
  .preview-actions .duration { font-size: 12px; }
  .preview :deep(.bar) { width: 48px; }
}
@media (max-height: 754px) {
  .preview :deep(.step-row) { padding-block: 9px; }
  .preview :deep(.step-list) { margin-block: 5px 9px; }
}
@media (prefers-reduced-motion: no-preference) {
  .preview-heading, .goal-block { animation: reveal 0.17s ease-out; }
  @keyframes reveal {
    from { opacity: 0.5; transform: translateY(3px); }
    to { opacity: 1; transform: none; }
  }
}
@media (prefers-reduced-motion: reduce) { .preview-actions, .goal-toggle { scroll-behavior: auto; } }
</style>
