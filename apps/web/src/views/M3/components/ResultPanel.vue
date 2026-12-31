<template>
  <div class="result-panel">
    <div v-if="!run" class="result-empty">暂无运行记录，运行开始后会展示结果与证据。</div>

    <template v-else>
      <!-- 终态 / 失败 / 停止原因 -->
      <el-alert
        v-if="outcome && !profileIssue"
        :type="outcome.type"
        :title="outcome.title"
        :description="outcome.description"
        :closable="false"
        show-icon
        class="result-alert"
      />

      <!-- 运行未结束时的提示 -->
      <div v-if="!terminal && !profileIssue && !run.result" class="result-running">
        运行尚未结束。结束后这里会展示结构化结果、失败原因与证据截图。
      </div>

      <!-- 成功或有结果 -->
      <div v-if="saved.present || saved.partial" class="result-block">
        <div class="evidence-head">
          <h2>{{ saved.partial ? saved.summary : '任务结果' }}</h2>
          <el-button
            v-if="terminal && saved.present && !saved.partial"
            type="primary"
            text
            :icon="Download"
            @click="exportResult"
          >导出 JSON</el-button>
        </div>
        <div v-if="saved.partial" class="answer">
          <p>结果保存时已截断<span v-if="saved.length">，原始长度为 {{ saved.length.toLocaleString() }} 个字符</span>。</p>
          <ResultValue v-if="saved.preview" name="已保存预览" :value="saved.preview" />
          <p v-else>没有可用的预览，请结合运行证据核对。</p>
        </div>
        <div v-else class="answer">
          <ResultValue v-for="[name, value] of layout.fields" :key="name" :name="name" :value="value" />
          <ResultValue v-if="!layout.fields.length && !layout.rows.length" name="" :value="run.result" />
          <table v-if="layout.columns.length" aria-label="任务结果">
            <thead>
              <tr>
                <th v-for="key in layout.columns" :key="key" scope="col">{{ key }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, index) in layout.rows" :key="index">
                <td v-for="key in layout.columns" :key="key" :data-label="key">{{ row[key] ?? '—' }}</td>
              </tr>
            </tbody>
          </table>
          <template v-else>
            <section v-for="(row, index) in layout.rows" :key="index" class="answer-row">
              <strong v-if="layout.rows.length > 1">第 {{ index + 1 }} 条</strong>
              <ResultValue v-for="(value, name) in row" :key="name" :name="name" :value="value" />
            </section>
          </template>
          <small v-if="layout.total > layout.rows.length && layout.rows.length">当前仅展示前 100 条，可展开下方数据查看其余记录。</small>
        </div>
        <details v-if="saved.present" class="result-json">
          <summary>查看已保存数据</summary>
          <pre class="result-pre">{{ prettyJson(run.result) }}</pre>
        </details>
      </div>
      <div v-else-if="terminal && run.status === 'SUCCEEDED'" class="result-block">
        <div class="result-block-title">结果</div>
        <div class="result-running">本次运行未返回结果，可查看证据截图或回放。</div>
      </div>

      <!-- 指标 -->
      <details class="run-data">
        <summary>运行用量与时间</summary>
        <div class="result-metrics">
          <div class="metric">
            <span class="metric-label">Token 消耗</span>
            <span>{{ formatTokens(run.tokensUsed) }}</span>
          </div>
          <div class="metric">
            <span class="metric-label">开始时间</span>
            <span>{{ formatDateTime(run.startedAt) }}</span>
          </div>
          <div class="metric">
            <span class="metric-label">结束时间</span>
            <span>{{ formatDateTime(run.finishedAt) }}</span>
          </div>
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
      <!-- 证据截图 -->
      <div class="result-block">
        <div class="evidence-head">
          <div class="result-block-title">
            证据截图
            <span class="evidence-count">{{ screenshots.length }}</span>
          </div>
          <el-button size="small" text type="primary" :loading="artifactsLoading" @click="emit('retry-artifacts')">
            刷新证据
          </el-button>
        </div>
        <el-alert
          v-if="artifactsError"
          type="error"
          :closable="false"
          show-icon
          :title="`证据列表加载失败：${artifactsError}`"
          class="result-alert"
        />
        <div v-if="screenshots.length > 0" class="evidence-grid">
          <EvidenceScreenshot
            v-for="shot in screenshots"
            :key="shot.artifactKey || shot.seq"
            :run-id="run.runId"
            :seq="shot.seq"
            :content-path="shot.contentPath"
            :label="shotLabel(shot)"
            :file-name="shot.fileName"
            :size-bytes="shot.sizeBytes"
            :width="shot.width"
            :height="shot.height"
            :ts="shot.ts"
          />
        </div>
        <div v-else-if="artifactsLoading" class="result-empty">正在加载证据列表…</div>
        <div v-else class="result-empty">
          暂无证据截图。{{
            run.evidenceScreenshots && run.evidenceScreenshots.length > 0
              ? '运行详情中记录了证据帧，可点击「刷新证据」重试拉取。'
              : ''
          }}
        </div>
        <div
          v-if="
            screenshots.length > 0 &&
            run.evidenceScreenshots &&
            run.evidenceScreenshots.length > screenshots.length
          "
          class="evidence-tip"
        >
          run 详情中另有 {{ run.evidenceScreenshots.length - screenshots.length }} 张证据帧未出现在产物列表中。
        </div>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Download } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import type { RunArtifact, RunDetail } from '@contracts/types'
import { resultFile, resultLayout, savedResult } from '../resultLayout'
import ResultValue from './ResultValue.vue'
import EvidenceScreenshot from './EvidenceScreenshot.vue'
import {
  formatDateTime,
  formatTokens,
  isTerminalStatus,
  prettyJson,
} from '../presentation'
import { runFailMessage } from '../errorMessages'

const props = withDefaults(
  defineProps<{
    profileIssue: boolean
    run: RunDetail | null
    artifacts: RunArtifact[]
    artifactsLoading?: boolean
    artifactsError?: string
  }>(),
  { artifactsLoading: false, artifactsError: '' },
)

const emit = defineEmits<{
  (e: 'retry-artifacts'): void
}>()

const terminal = computed(() => isTerminalStatus(props.run?.status))

const saved = computed(() => savedResult(props.run?.result, props.run?.resultTruncated))

const layout = computed(() => resultLayout(props.run?.result))

function exportResult() {
  const run = props.run
  if (!run || !terminal.value) return
  try {
    const file = resultFile(run.result, run.resultTruncated)
    if (!file) return
    const link = document.createElement('a')
    link.download = `result-${run.runId}.json`
    link.href = URL.createObjectURL(file)
    try {
      link.click()
    } finally {
      // 浏览器可能在 click 返回后才开始读取文件。
      setTimeout(() => URL.revokeObjectURL(link.href), 1000)
    }
  } catch {
    ElMessage.error('结果导出失败，请重试或展开已保存数据查看。')
  }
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

interface Outcome {
  type: 'error' | 'info'
  title: string
  description: string
}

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
      type: 'info',
      title: reason ? `任务已停止：${reason}` : '任务已停止',
      description: r.errorMessage || '任务被手动停止或按配置停止。',
    }
  }
  return null
})

function shotLabel(shot: RunArtifact): string {
  if (shot.step !== null && shot.step !== undefined) return `第 ${shot.step} 步`
  return `证据 #${shot.seq}`
}
</script>

<style scoped>
.result-panel {
  display: flex;
  flex-direction: column;
  gap: 18px;
}
.result-empty {
  padding: 22px 16px;
  text-align: center;
  font-size: 13px;
  line-height: 1.7;
  color: var(--muted);
  background: var(--soft);
  border: 1px dashed var(--line-strong, var(--line));
  border-radius: 14px;
}
.result-running {
  padding: 12px 14px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--muted);
  background: var(--soft);
  border-radius: 12px;
}
.result-alert {
  margin-bottom: 0;
}
.result-block {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.result-block-title {
  font-size: 15px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--ink);
}
.answer, .answer-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 20px;
}
.answer {
  container-type: inline-size;
  margin-bottom: 10px;
}
.answer-row + .answer-row {
  padding-top: 18px;
  border-top: 1px solid var(--line);
}
.answer-row > strong {
  color: var(--muted);
  font-size: 13px;
}
.result-json {
  font-size: 13px;
  color: var(--muted);
}
.result-json summary {
  cursor: pointer;
  color: var(--action-text);
  font-weight: 500;
  user-select: none;
}
.result-json summary:hover {
  text-decoration: underline;
  text-underline-offset: 2px;
}
.result-pre {
  margin: 10px 0 0;
  padding: 12px 14px;
  max-height: 260px;
  overflow: auto;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--ink);
  background: var(--soft);
  border: 1px solid var(--line);
  border-radius: 12px;
  white-space: pre-wrap;
  word-break: break-word;
  font-family: var(--mono);
}
.result-metrics {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(180px, 100%), 1fr));
  gap: 12px 18px;
  padding: 14px 16px;
  background: var(--soft);
  border: 1px solid transparent;
  border-radius: 14px;
}
.metric {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}
.metric-wide {
  grid-column: 1 / -1;
}
.metric-label {
  font-size: 12px;
  color: var(--muted);
}
.metric-value {
  font-size: 13px;
  line-height: 1.55;
  color: var(--ink);
  word-break: break-word;
}
.metric-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}
.evidence-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.evidence-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  margin-left: 2px;
  padding: 1px 7px;
  font-size: 11px;
  font-weight: 600;
  color: var(--muted);
  background: var(--soft);
  border-radius: 999px;
  font-variant-numeric: tabular-nums;
  vertical-align: 1px;
}
.evidence-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(260px, 100%), 1fr));
  gap: 14px;
  align-items: start;
}
.evidence-head .el-button {
  min-height: 36px;
  font-weight: 550;
  color: var(--action-text);
}
.evidence-tip {
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-color-warning);
}
h2 {
  margin: 0 0 4px;
  font-size: 16px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--ink);
}
table {
  width: 100%;
  text-align: left;
  border-collapse: collapse;
  table-layout: fixed;
}
th,
td {
  vertical-align: top;
  padding: 12px;
  border-bottom: 1px solid var(--line);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
th {
  background: var(--soft);
  color: var(--muted);
  font-size: 13px;
  font-weight: 550;
}
td {
  color: var(--ink);
  font-size: 14px;
}
tbody tr:last-child td {
  border-bottom: 0;
}
@container (max-width: 520px) {
  table, tbody, tr {
    display: block;
  }
  thead {
    position: absolute;
    clip-path: inset(50%);
    width: 1px;
    height: 1px;
    overflow: hidden;
  }
  tr {
    padding-block: 8px;
    border-block-end: 1px solid var(--line);
  }
  td {
    display: grid;
    grid-template-columns: 30% 1fr;
    gap: 12px;
    border: none;
    padding: 4px 0;
  }
  td::before {
    content: attr(data-label);
    color: var(--muted);
  }
}
.run-data summary {
  cursor: pointer;
  color: var(--muted);
  font-size: 13px;
}
.run-data[open] summary {
  margin-bottom: 10px;
}
</style>
