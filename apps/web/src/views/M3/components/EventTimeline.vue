<template>
  <div class="event-timeline">
    <div class="timeline-head">
      <span class="timeline-title">事件流 <span class="timeline-count">{{ events.length }}</span></span>
      <nav v-if="events.length > pageSize" class="timeline-pager" aria-label="事件分页">
        <span class="timeline-tip" aria-live="polite">{{ start + 1 }}–{{ end }} / {{ events.length }}</span>
        <button type="button" :disabled="start === 0" @click="moveTo(start)">更早</button>
        <button type="button" :disabled="end === events.length" @click="moveTo(end + pageSize)">较新</button>
        <button type="button" :disabled="end === events.length" @click="moveTo(events.length)">回到最新</button>
      </nav>
      <span v-else class="timeline-tip">最新事件在前</span>
    </div>
    <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" class="timeline-alert" />
    <div v-if="ordered.length === 0" class="timeline-empty"><span v-if="loading">正在拉取事件…</span><span v-else>{{ emptyText }}</span></div>
    <div v-else ref="list" class="timeline-list" :style="{ maxHeight: height }">
      <div v-for="item in ordered" :key="item.ev.seq" class="timeline-item" :class="`is-${item.line.tone}`">
        <div class="timeline-dot" />
        <div class="timeline-body">
          <div class="timeline-row">
            <span class="timeline-seq">#{{ item.ev.seq }}</span>
            <span class="timeline-type">{{ eventTypeLabel(item.ev.type) }}</span>
            <span v-if="item.ev.step !== null && item.ev.step !== undefined" class="timeline-chip"> 第 {{ item.ev.step }} 步 </span>
            <span class="timeline-chip timeline-actor">{{ actorLabel(item.ev.actor) }}</span>
            <span class="timeline-time" :title="formatDateTime(item.ev.ts)">{{ formatClock(item.ev.ts) }}</span>
          </div>
          <div class="timeline-main">{{ item.line.main }}</div>
          <div v-if="item.line.sub" class="timeline-sub">{{ item.line.sub }}</div>
          <details v-if="item.ev.payload != null" class="timeline-details" @toggle="toggleData(item.ev.seq, $event)">
            <summary>查看事件数据</summary>
            <pre v-if="expanded.has(item.ev.seq)" class="timeline-pre">{{ prettyJson(item.ev.payload) }}</pre>
          </details>
        </div>
      </div>
    </div>
  </div>
</template>
<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import type { TaskEvent } from '@contracts/types'
import { actionLabel, eventTypeLabel, formatClock, formatDateTime, payloadNumber, payloadRecord, payloadString,
  prettyJson, statusMeta } from '../presentation'
import { eventErrorText } from '../errorMessages'
const props = withDefaults(defineProps<{ events: TaskEvent[]; loading?: boolean; error?: string; height?: string; emptyText?: string }>(),
  { loading: false, error: '', height: '560px', emptyText: '暂无事件；事件会在运行开始后陆续出现。'})
type Tone = 'info' | 'success' | 'warning' | 'danger'
interface EventLine { main: string; sub: string; tone: Tone }
function actorLabel(actor: TaskEvent['actor'] | undefined | null): string {
  switch (actor) {
    case 'AGENT': return 'Agent'
    case 'HUMAN': return '人工'
    case 'SYSTEM': return '系统'
    default: return actor ? String(actor) : '未知'
  }
}
function lineOf(ev: TaskEvent): EventLine {
  const payload = payloadRecord(ev)
  let main = eventTypeLabel(ev.type), sub = '', tone: Tone = 'info'
  switch (ev.type) {
    case 'run.created':
      main = '任务运行已创建'
      break
    case 'run.step.start':
      main = `开始第 ${ev.step ?? '?'} 步`
      break
    case 'agent.action': {
      main = `Agent 动作：${actionLabel(ev.action)}`
      const latency = payloadNumber(ev, 'latencyMs')
      if (latency !== null) sub = `耗时 ${latency} ms`
      break
    }
    case 'agent.observe': {
      const ok = payload ? payload.ok : undefined
      if (ev.errorCode || ok === false) { main = '观察 / 动作失败'; tone = 'danger' } else { main = '观察完成' }
      break
    }
    case 'human.takeover':
      main = '人工接管：控制权已交给用户'
      tone = 'warning'
      break
    case 'human.return':
      main = '归还控制：Agent 继续执行'
      tone = 'success'
      break
    case 'confirm.request': {
      const question = payloadString(ev, 'question') || payloadString(ev, 'message') || 'Agent 请求人工确认'
      main = `待确认：${question}`
      tone = 'warning'
      break
    }
    case 'confirm.resolved': {
      const decision = payloadString(ev, 'decision')
      if (decision === 'approve') { main = '人工已批准'; tone = 'success' } else if (decision === 'reject') {
        main = '人工已驳回'
        tone = 'warning'
      } else { main = '确认已处理' }
      const note = payloadString(ev, 'note')
      if (note) sub = `说明：${note}`
      break
    }
    case 'artifact.screenshot':
      main = '已保存证据截图'
      break
    case 'run.waiting_config':
      main = '运行配置需要处理：请重选 Profile 后重新发起 run'
      tone = 'warning'
      break
    case 'run.finished': {
      const meta = statusMeta(ev.status)
      main = `运行结束：${meta.label}`
      if (ev.status === 'FAILED') tone = 'danger'
      else if (ev.status === 'SUCCEEDED') tone = 'success'
      else tone = 'info'
      const duration = payloadNumber(ev, 'durationMs'), tokens = payloadNumber(ev, 'tokensUsed')
      const parts: string[] = []
      if (duration !== null) parts.push(`耗时 ${duration} ms`)
      if (tokens !== null) parts.push(`${tokens} tokens`)
      if (parts.length > 0) sub = parts.join(' · ')
      break
    }
    default:
      break
  }
  if (ev.errorCode) {
    const errText = eventErrorText(ev.type, ev.errorCode)
    if (errText) sub = sub ? `${sub} · ${errText}` : errText
    if (ev.type !== 'run.finished' && ev.type !== 'run.waiting_config' && ev.type !== 'confirm.request') tone = 'danger'
  }
  if (ev.errorMessage) sub = sub ? `${sub} · ${ev.errorMessage}` : ev.errorMessage
  if (ev.screenshotKey) sub = sub ? `${sub} · 截图 ${ev.screenshotKey}` : `截图 ${ev.screenshotKey}`
  if (ev.type === 'confirm.request') {
    const options = payload?.options
    if (Array.isArray(options) && options.length > 0) {
      const labels = options.map((o) => {
        if (typeof o === 'string') return o
        if (o && typeof o === 'object') {
          const rec = o as Record<string, unknown>
          return String(rec.label ?? rec.text ?? rec.value ?? JSON.stringify(rec))
        }
        return String(o)
      })
      sub = sub ? `${sub} · 选项：${labels.join(' / ')}` : `选项：${labels.join(' / ')}`
    }
  }
  return { main, sub, tone }
}

const pageSize = 100
const list = ref<HTMLElement>()
const anchor = ref<number | null>(null)
const expanded = reactive(new Set<number>())
// useRunEvents 已按 seq 升序去重。翻阅历史时按序号定位，实时新增事件不会挤走当前页。
const end = computed(() => {
  const seq = anchor.value
  if (seq === null) return props.events.length
  let low = 0, high = props.events.length
  while (low < high) {
    const mid = Math.floor((low + high) / 2)
    if (props.events[mid].seq <= seq) low = mid + 1
    else high = mid
  }
  return low
})
const start = computed(() => Math.max(0, end.value - pageSize))
const ordered = computed(() => props.events.slice(start.value, end.value).reverse()
  .map(ev => ({ ev, line: lineOf(ev) })))

function moveTo(position: number) {
  anchor.value = position >= props.events.length ? null : props.events[position - 1].seq
  expanded.clear()
  if (list.value) list.value.scrollTop = 0
}
function toggleData(seq: number, event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open) expanded.add(seq)
  else expanded.delete(seq)
}
</script>
<style scoped>
.event-timeline { display: flex; flex-direction: column; gap: 12px; }
.timeline-head { display: flex; align-items: baseline; justify-content: space-between; flex-wrap: wrap; gap: 6px 12px; }
.timeline-title { font-size: 15px; font-weight: 650; letter-spacing: -0.01em; color: var(--ink); }
.timeline-count { display: inline-flex; align-items: center; justify-content: center; min-width: 22px; margin-left: 2px; padding: 1px 7px; font-size: 11px;
  font-weight: 600; color: var(--muted); background: var(--soft); border-radius: 999px; font-variant-numeric: tabular-nums; vertical-align: 1px; }
.timeline-tip { font-size: 12px; color: var(--muted); }
.timeline-pager { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; font-variant-numeric: tabular-nums; }
.timeline-pager button { border: 0; border-radius: 8px; min-height: 32px; padding: 0 9px; background: transparent;
  cursor: pointer; color: var(--action-text); font-size: 13px; }
.timeline-pager button:enabled:hover { background: var(--soft); }
.timeline-pager button:disabled { color: var(--muted); opacity: .6; cursor: default; }
.timeline-empty { padding: 24px 14px; text-align: center; font-size: 13px; line-height: 1.7; color: var(--muted); background: var(--soft);
  border: 1px dashed var(--line-strong, var(--line)); border-radius: 14px; }
.timeline-list { overflow-y: auto; padding: 2px 4px 2px 0; display: flex; flex-direction: column; gap: 8px; }
.timeline-item { display: flex; gap: 10px; padding: 10px 12px 10px 10px; background: var(--alt); border: 1px solid var(--line); border-radius: 12px; }
.timeline-dot { flex-shrink: 0; width: 8px; height: 8px; margin-top: 5px; border-radius: 50%; background: var(--line); }
.timeline-item.is-success .timeline-dot { background: var(--el-color-success);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--el-color-success) 14%, transparent); }
.timeline-item.is-warning .timeline-dot { background: var(--el-color-warning);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--el-color-warning) 14%, transparent); }
.timeline-item.is-danger .timeline-dot { background: var(--el-color-danger);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--el-color-danger) 13%, transparent); }
.timeline-item.is-info .timeline-dot { background: var(--action-fill); box-shadow: 0 0 0 3px color-mix(in srgb, var(--action-fill) 13%, transparent); }
.timeline-body { flex: 1; min-width: 0; }
.timeline-row { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; font-size: 12px; color: var(--muted); }
.timeline-seq { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 11px; color: var(--muted); }
.timeline-type { color: var(--muted); font-weight: 550; }
.timeline-chip { padding: 0 7px; line-height: 18px; background: var(--soft); border-radius: 999px; font-size: 11px; }
.timeline-time { margin-left: auto; font-variant-numeric: tabular-nums; }
.timeline-main { margin-top: 5px; font-size: 13px; line-height: 1.6; color: var(--ink); word-break: break-word; }
.timeline-sub { margin-top: 4px; font-size: 12px; line-height: 1.6; color: var(--muted); word-break: break-word; }
.timeline-details { margin-top: 7px; font-size: 12px; color: var(--muted); }
.timeline-details summary { cursor: pointer; color: var(--action-text); font-weight: 500; user-select: none; }
.timeline-details summary:hover { text-decoration: underline; text-underline-offset: 2px; }
.timeline-pre { margin: 8px 0 0; padding: 10px 12px; max-height: 220px; overflow: auto; font-size: 12px; line-height: 1.6; font-family: var(--mono);
  color: var(--ink); background: var(--soft); border: 1px solid var(--line); border-radius: 10px; white-space: pre-wrap; word-break: break-word; }
@media (max-width: 700px) {
  .timeline-item { padding: 10px 11px 10px 10px; }
  .timeline-pager button { min-height: 44px; }
  .timeline-details summary { display: flex; align-items: center; min-height: 44px; }
}
</style>
