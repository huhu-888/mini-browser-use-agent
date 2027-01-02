<template>
  <div class="result-panel">
    <div v-if="!run" class="result-empty">暂无运行记录，运行开始后会展示结果与证据。</div>
    <template v-else>
      <el-alert v-if="outcome && !profileIssue" :type="outcome.type" :title="outcome.title"
        :description="outcome.description" :closable="false" show-icon class="result-alert" />
      <div v-if="!terminal && !profileIssue && !run.result" class="result-running"> 运行尚未结束。结束后这里会展示结构化结果、失败原因与证据截图。 </div>
      <div v-if="saved.present || saved.partial" :key="run.runId" class="result-block">
        <div class="evidence-head">
          <h2>{{ saved.partial ? saved.summary : '任务结果' }}</h2>
          <el-button v-if="terminal && saved.present && !saved.partial" type="primary" text :icon="Download"
            @click="exportResult">导出 JSON</el-button>
        </div>
        <div v-if="saved.partial" class="answer">
          <p>结果保存时已截断<span v-if="saved.length">，原始长度为 {{ saved.length.toLocaleString() }} 个字符</span>。</p>
          <ResultValue v-if="saved.preview" name="已保存预览" :value="saved.preview" />
          <p v-else>没有可用的预览，请结合运行证据核对。</p>
        </div>
        <div v-else class="answer">
          <template v-for="[name, value] in layout.fields" :key="name">
            <div v-if="name === 'note' || name === '说明'" class="result-note">
              <el-icon aria-hidden="true"><InfoFilled /></el-icon>
              <ResultValue name="" :value="value" />
            </div>
            <ResultValue v-else :name="name" :value="value" />
          </template>
          <ResultRecords v-for="pages in layout.groups" :key="pages[0].name" :pages="pages" :books="books" />
        </div>
        <details v-if="saved.present" class="result-json">
          <summary>查看已保存数据<span>JSON</span></summary>
          <ResultCode saved language="JSON" :text="JSON.stringify(run.result, null, 2)" />
        </details>
      </div>
      <div v-else-if="terminal && run.status === 'SUCCEEDED'" class="result-block">
        <div class="result-block-title">结果</div>
        <div class="result-running">本次运行未返回结果，可查看证据截图或回放。</div>
      </div>
      <details class="run-data">
        <summary>运行用量与时间</summary>
        <div class="result-metrics">
          <div class="metric"><span class="metric-label">Token 消耗</span><span>{{ formatTokens(run.tokensUsed) }}</span></div>
          <div class="metric"><span class="metric-label">开始时间</span><span>{{ formatDateTime(run.startedAt) }}</span></div>
          <div class="metric"><span class="metric-label">结束时间</span><span>{{ formatDateTime(run.finishedAt) }}</span></div>
          <div v-if="tokenDetail" class="metric metric-wide">
            <span class="metric-label">Token 明细</span>
            <span class="metric-value">{{ tokenDetail }}</span>
          </div>
          <div v-if="run.errorCode" class="metric metric-wide">
            <span class="metric-label">错误码</span>
            <span class="metric-value metric-code">{{ run.errorCode }}</span>
          </div>
          <div v-if="run.failureSeq" class="metric">
            <span class="metric-label">失败事件</span>
            <span class="metric-value">#{{ run.failureSeq }}</span>
          </div>
          <div v-if="run.errorMessage" class="metric metric-wide">
            <span class="metric-label">原始错误信息</span>
            <span class="metric-value">{{ run.errorMessage }}</span>
          </div>
          <div v-if="run.evidenceRetentionUntil" class="metric metric-wide">
            <span class="metric-label">证据保留至</span>
            <span class="metric-value">{{ formatDateTime(run.evidenceRetentionUntil) }}</span>
          </div>
        </div>
      </details>
      <div class="result-block">
        <div class="evidence-head">
          <div class="result-block-title"> 证据截图 <span class="evidence-count">{{ screenshots.length }}</span></div>
          <el-button size="small" text type="primary" :loading="artifactsLoading" @click="emit('retry-artifacts')"> 刷新证据 </el-button>
        </div>
        <el-alert v-if="artifactsError" type="error" :closable="false" show-icon
          :title="`证据列表加载失败：${artifactsError}`" class="result-alert" />
        <div v-if="screenshots.length > 0" class="evidence-grid">
          <EvidenceScreenshot v-for="shot in screenshots" :key="shot.artifactKey || shot.seq" :run-id="run.runId"
            :seq="shot.seq" :content-path="shot.contentPath" :label="shotLabel(shot)" :file-name="shot.fileName"
            :size-bytes="shot.sizeBytes" :width="shot.width" :height="shot.height" :ts="shot.ts" />
        </div>
        <div v-else-if="artifactsLoading" class="result-empty">正在加载证据列表…</div>
        <div v-else class="result-empty">
          暂无证据截图。{{
            run.evidenceScreenshots && run.evidenceScreenshots.length > 0
              ? '运行详情中记录了证据帧，可点击「刷新证据」重试拉取。'
              : ''
          }}
        </div>
        <div v-if=" screenshots.length > 0 && run.evidenceScreenshots && run.evidenceScreenshots.length > screenshots.length "
          class="evidence-tip">
          run 详情中另有 {{ run.evidenceScreenshots.length - screenshots.length }} 张证据帧未出现在产物列表中。
        </div>
      </div></template>
  </div>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import { Download, InfoFilled } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import type { RunArtifact, RunDetail } from '@contracts/types'
import { resultFile, resultLayout, savedResult } from '../resultLayout'
import ResultRecords from './ResultRecords.vue'
import ResultCode from './ResultCode.vue'
import ResultValue from './ResultValue.vue'
import EvidenceScreenshot from './EvidenceScreenshot.vue'
import { formatDateTime, formatTokens, isTerminalStatus } from '../presentation'
import { runFailMessage } from '../errorMessages'
const props = withDefaults(defineProps<{ profileIssue: boolean; run: RunDetail | null; artifacts: RunArtifact[]; artifactsLoading?: boolean;
  artifactsError?: string }>(), { artifactsLoading: false, artifactsError: '' })
const emit = defineEmits<{ (e: 'retry-artifacts'): void }>()
const terminal = computed(() => isTerminalStatus(props.run?.status))
const saved = computed(() => savedResult(props.run?.result, props.run?.resultTruncated))
const layout = computed(() => resultLayout(props.run?.result))
const books = computed(() => layout.value.fields.some(([name, value]) =>
  ['note', '说明', 'summary'].includes(name) && typeof value === 'string' && /图书|书名|书籍/.test(value)))
function exportResult() {
  const run = props.run
  if (!run || !terminal.value) return
  try {
    const file = resultFile(run.result, run.resultTruncated)
    if (!file) return
    const link = document.createElement('a')
    link.download = `result-${run.runId}.json`
    link.href = URL.createObjectURL(file)
    try { link.click() } finally {
      setTimeout(() => URL.revokeObjectURL(link.href), 1000)
    }
  } catch { ElMessage.error('结果导出失败，请重试或展开已保存数据查看。') }
}
const screenshots = computed(() => {
  const list = Array.isArray(props.artifacts) ? props.artifacts : []
  return list.filter((a) => a && a.kind === 'SCREENSHOT').slice().sort((a, b) => a.seq - b.seq)
})
const tokenDetail = computed(() => {
  const r = props.run
  if (!r) return ''
  const parts: string[] = []
  if (typeof r.inputTokens === 'number') parts.push(`输入 ${formatTokens(r.inputTokens)}`)
  if (typeof r.cachedTokens === 'number') parts.push(`其中缓存 ${formatTokens(r.cachedTokens)}`)
  if (typeof r.outputTokens === 'number') parts.push(`输出 ${formatTokens(r.outputTokens)}`)
  if (typeof r.budgetTokens === 'number') parts.push(`预算 ${formatTokens(r.budgetTokens)}`)
  return parts.join(' · ')
})
interface Outcome { type: 'error' | 'info'; title: string; description: string }
const outcome = computed<Outcome | null>(() => {
  const r = props.run
  if (!r) return null
  if (r.status === 'FAILED') {
    const reason = r.errorCode ? runFailMessage(r.errorCode) : ''
    const title = reason ? `任务失败：${reason}` : '任务执行失败'
    const description = r.errorMessage || (r.errorCode ? `错误码：${r.errorCode}` : '未提供更多错误信息。')
    return { type: 'error', title, description }
  }
  if (r.status === 'STOPPED') {
    const reason = r.errorCode ? runFailMessage(r.errorCode) : ''
    return {
      type: 'info', title: reason ? `任务已停止：${reason}` : '任务已停止', description: r.errorMessage || '任务被手动停止或按配置停止。' }
  }
  return null
})
function shotLabel(shot: RunArtifact): string {
  if (shot.step !== null && shot.step !== undefined) return `第 ${shot.step} 步`
  return `证据 #${shot.seq}`
}</script>
<style scoped>
.result-panel { display: flex; flex-direction: column; gap: 18px; }
.result-empty { padding: 22px 16px; text-align: center; font-size: 13px; line-height: 1.7; color: var(--muted); background: var(--soft);
  border: 1px dashed var(--line-strong, var(--line)); border-radius: 14px; }
.result-running { padding: 12px 14px; font-size: 13px; line-height: 1.7; color: var(--muted); background: var(--soft); border-radius: 12px; }
.result-alert { margin-bottom: 0; }
.result-block { display: flex; flex-direction: column; gap: 10px; }
.result-block-title { font-size: 15px; font-weight: 650; letter-spacing: -0.01em; color: var(--ink); }
.answer { display: grid; grid-template-columns: minmax(0, 1fr); gap: 18px; container-type: inline-size; margin: 4px 0; }
.result-note {
  display: flex; align-items: flex-start; gap: 10px; padding: 12px 14px;
  border-radius: 12px; background: color-mix(in srgb, var(--action-soft) 55%, var(--paper));
}
.result-note > .el-icon { flex: none; margin-top: 4px; color: var(--action-text); font-size: 16px; }
.result-note :deep(p) { font-size: 14px; line-height: 1.7; max-width: none; }
.result-json { min-width: 0; font-size: 13px; color: var(--muted); }
.result-json summary { cursor: pointer; font-weight: 500; user-select: none; padding: 7px 0; }
.result-json summary span { font: 12px var(--mono); margin-left: 6px; }
.result-json summary:hover { color: var(--action-text); }
.result-json[open] summary { margin-bottom: 6px; }
.result-metrics { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(180px, 100%), 1fr)); gap: 12px 18px; padding: 14px 16px;
  background: var(--soft); border: 1px solid transparent; border-radius: 14px; }
.metric { display: flex; flex-direction: column; gap: 3px; min-width: 0; }
.metric-wide { grid-column: 1 / -1; }
.metric-label { font-size: 12px; color: var(--muted); }
.metric-value { font-size: 13px; line-height: 1.55; color: var(--ink); word-break: break-word; }
.metric-code { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; }
.evidence-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.evidence-count { display: inline-flex; align-items: center; justify-content: center; min-width: 22px; margin-left: 2px; padding: 1px 7px; font-size: 11px;
  font-weight: 600; color: var(--muted); background: var(--soft); border-radius: 999px; font-variant-numeric: tabular-nums; vertical-align: 1px; }
.evidence-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(260px, 100%), 1fr)); gap: 14px; align-items: start; }
.evidence-head .el-button { min-height: 36px; font-weight: 550; color: var(--action-text); }
.evidence-tip { font-size: 12px; line-height: 1.6; color: var(--el-color-warning); }
h2 { margin: 0 0 4px; font-size: 16px; font-weight: 650; letter-spacing: -0.01em; color: var(--ink); }
.run-data summary { cursor: pointer; color: var(--muted); font-size: 13px; }
.run-data[open] summary { margin-bottom: 10px; }
</style>
