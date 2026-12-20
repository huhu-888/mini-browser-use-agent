<template>
  <div class="event-timeline">
    <div class="timeline-head">
      <span class="timeline-title">事件流<span class="timeline-count">{{ ordered.length }}</span></span>
      <span class="timeline-tip">每秒增量拉取 · 按 seq 去重 · 最新在前</span>
    </div>

    <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" class="timeline-alert" />

    <div v-if="ordered.length === 0" class="timeline-empty">
      <span v-if="loading">正在拉取事件…</span>
      <span v-else>{{ emptyText }}</span>
    </div>
    <div v-else class="timeline-list" :style="{ maxHeight: height }">
      <div v-for="item in ordered" :key="item.ev.seq" class="timeline-item" :class="`is-${item.line.tone}`">
        <div class="timeline-dot" />
        <div class="timeline-body">
          <div class="timeline-row">
            <span class="timeline-seq">#{{ item.ev.seq }}</span>
            <span class="timeline-type">{{ eventTypeLabel(item.ev.type) }}</span>
            <span v-if="item.ev.step !== null && item.ev.step !== undefined" class="timeline-chip">第 {{ item.ev.step }} 步</span>
            <span class="timeline-chip timeline-actor">{{ actorLabel(item.ev.actor) }}</span>
            <span class="timeline-time" :title="formatDateTime(item.ev.ts)">{{ formatClock(item.ev.ts) }}</span>
          </div>
          <div class="timeline-main">{{ item.line.main }}</div>
          <div v-if="item.line.sub" class="timeline-sub">{{ item.line.sub }}</div>
          <details v-if="item.line.hasPayload" class="timeline-details">
            <summary>查看事件数据</summary>
            <pre class="timeline-pre">{{ item.line.payloadText }}</pre>
          </details>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { TaskEvent } from '@contracts/types'
import {
  actionLabel,
  eventTypeLabel,
  formatClock,
  formatDateTime,
  payloadNumber,
  payloadRecord,
  payloadString,
  prettyJson,
  statusMeta,
} from '../presentation'
import { eventErrorText } from '../errorMessages'

const props = withDefaults(
  defineProps<{
    events: TaskEvent[]
    loading?: boolean
    error?: string
    height?: string
    emptyText?: string
  }>(),
  {
    loading: false,
    error: '',
    height: '560px',
    emptyText: '暂无事件；事件会在运行开始后陆续出现。',
  },
)

type Tone = 'info' | 'success' | 'warning' | 'danger'

interface EventLine {
  main: string
  sub: string
  tone: Tone
  hasPayload: boolean
  payloadText: string
}

function actorLabel(actor: TaskEvent['actor'] | undefined | null): string {
  switch (actor) {
    case 'AGENT':
      return 'Agent'
    case 'HUMAN':
      return '人工'
    case 'SYSTEM':
      return '系统'
    default:
      return actor ? String(actor) : '未知'
  }
}

function lineOf(ev: TaskEvent): EventLine {
  const payload = payloadRecord(ev)
  let main = eventTypeLabel(ev.type)
  let sub = ''
  let tone: Tone = 'info'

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
      if (ev.errorCode || ok === false) {
        main = '观察 / 动作失败'
        tone = 'danger'
      } else {
        main = '观察完成'
      }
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
      if (decision === 'approve') {
        main = '人工已批准'
        tone = 'success'
      } else if (decision === 'reject') {
        main = '人工已驳回'
        tone = 'warning'
      } else {
        main = '确认已处理'
      }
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
      const duration = payloadNumber(ev, 'durationMs')
      const tokens = payloadNumber(ev, 'tokensUsed')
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

  return {
    main,
    sub,
    tone,
    hasPayload: ev.payload !== null && ev.payload !== undefined,
    payloadText: prettyJson(ev.payload),
  }
}

const ordered = computed(() => {
  const list = Array.isArray(props.events) ? props.events : []
  return list
    .slice()
    .sort((a, b) => a.seq - b.seq)
    .reverse()
    .map((ev) => ({ ev, line: lineOf(ev) }))
})
</script>

<style scoped>
.event-timeline {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.timeline-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 12px;
}
.timeline-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.timeline-count {
  margin-left: 6px;
  padding: 1px 8px;
  font-size: 12px;
  font-weight: 400;
  color: #606266;
  background: #f0f2f5;
  border-radius: 10px;
}
.timeline-tip {
  font-size: 12px;
  color: #909399;
}
.timeline-empty {
  padding: 28px 12px;
  text-align: center;
  font-size: 13px;
  color: #909399;
  background: #fafafa;
  border: 1px dashed #e4e7ed;
  border-radius: 8px;
}
.timeline-list {
  overflow-y: auto;
  padding: 4px 4px 4px 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.timeline-item {
  display: flex;
  gap: 10px;
  padding: 8px 10px 8px 8px;
  background: #fafbfc;
  border: 1px solid #eef0f3;
  border-left: 3px solid #c0c4cc;
  border-radius: 6px;
}
.timeline-item.is-success {
  border-left-color: #67c23a;
}
.timeline-item.is-warning {
  border-left-color: #e6a23c;
}
.timeline-item.is-danger {
  border-left-color: #f56c6c;
}
.timeline-item.is-info {
  border-left-color: #409eff;
}
.timeline-dot {
  flex-shrink: 0;
  width: 7px;
  height: 7px;
  margin-top: 6px;
  border-radius: 50%;
  background: #c0c4cc;
}
.timeline-item.is-success .timeline-dot {
  background: #67c23a;
}
.timeline-item.is-warning .timeline-dot {
  background: #e6a23c;
}
.timeline-item.is-danger .timeline-dot {
  background: #f56c6c;
}
.timeline-item.is-info .timeline-dot {
  background: #409eff;
}
.timeline-body {
  flex: 1;
  min-width: 0;
}
.timeline-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 8px;
  font-size: 12px;
  color: #909399;
}
.timeline-seq {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  color: #606266;
}
.timeline-type {
  color: #606266;
  font-weight: 500;
}
.timeline-chip {
  padding: 0 6px;
  line-height: 18px;
  background: #f0f2f5;
  border-radius: 4px;
}
.timeline-time {
  margin-left: auto;
  font-variant-numeric: tabular-nums;
}
.timeline-main {
  margin-top: 4px;
  font-size: 13px;
  line-height: 1.55;
  color: #303133;
  word-break: break-word;
}
.timeline-sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 1.55;
  color: #606266;
  word-break: break-word;
}
.timeline-details {
  margin-top: 6px;
  font-size: 12px;
  color: #606266;
}
.timeline-details summary {
  cursor: pointer;
  color: #409eff;
  user-select: none;
}
.timeline-pre {
  margin: 6px 0 0;
  padding: 8px;
  max-height: 220px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.5;
  color: #303133;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
