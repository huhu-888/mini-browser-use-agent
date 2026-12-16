<template>
  <div class="result-panel">
    <div class="result-head">
      <span class="result-title">运行结果与证据</span>
      <span v-if="run" class="result-sub">run {{ run.runId }}</span>
    </div>

    <div v-if="!run" class="result-empty">暂无运行记录，运行开始后会展示结果与证据。</div>

    <template v-else>
      <!-- 终态 / 失败 / 停止原因 -->
      <el-alert
        v-if="outcome"
        :type="outcome.type"
        :title="outcome.title"
        :description="outcome.description"
        :closable="false"
        show-icon
        class="result-alert"
      />

      <!-- 运行未结束时的提示 -->
      <div v-if="!terminal && !run.result" class="result-running">
        运行尚未结束。结束后这里会展示结构化结果、失败原因与证据截图。
      </div>

      <!-- 成功或有结果 -->
      <div v-if="hasResult" class="result-block">
        <div class="result-block-title">结果</div>
        <p v-if="summary" class="result-summary">{{ summary }}</p>
        <details class="result-json" :open="!summary">
          <summary>查看完整结果数据</summary>
          <pre class="result-pre">{{ prettyJson(run.result) }}</pre>
        </details>
      </div>
      <div v-else-if="terminal && run.status === 'SUCCEEDED'" class="result-block">
        <div class="result-block-title">结果</div>
        <div class="result-running">运行成功，但没有返回结构化结果数据。</div>
      </div>

      <!-- 指标 -->
      <div class="result-metrics">
        <div class="metric">
          <span class="metric-label">最终状态</span>
          <span class="metric-value"><RunStatusTag :status="run.status" size="small" /></span>
        </div>
        <div class="metric">
          <span class="metric-label">步数</span>
          <span class="metric-value">{{ formatSteps(run.stepsUsed, run.maxSteps) }}</span>
        </div>
        <div class="metric">
          <span class="metric-label">Token 消耗</span>
          <span class="metric-value">{{ formatTokens(run.tokensUsed) }}</span>
        </div>
        <div class="metric">
          <span class="metric-label">耗时</span>
          <span class="metric-value">{{ formatDuration(run.durationMs) }}</span>
        </div>
        <div class="metric">
          <span class="metric-label">开始时间</span>
          <span class="metric-value">{{ run.startedAt ? formatDateTime(run.startedAt) : '尚未开始' }}</span>
        </div>
        <div class="metric">
          <span class="metric-label">结束时间</span>
          <span class="metric-value">{{ run.finishedAt ? formatDateTime(run.finishedAt) : '未结束' }}</span>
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

      <!-- 证据截图 -->
      <div class="result-block">
        <div class="evidence-head">
          <div class="result-block-title">证据截图<span class="evidence-count">{{ screenshots.length }}</span></div>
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
          暂无证据截图。{{ run.evidenceScreenshots && run.evidenceScreenshots.length > 0 ? '运行详情中记录了证据帧，可点击「刷新证据」重试拉取。' : '' }}
        </div>
        <div v-if="screenshots.length > 0 && run.evidenceScreenshots && run.evidenceScreenshots.length > screenshots.length" class="evidence-tip">
          run 详情中另有 {{ run.evidenceScreenshots.length - screenshots.length }} 张证据帧未出现在产物列表中。
        </div>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { RunArtifact, RunDetail, TaskDetail } from '@contracts/types'
import RunStatusTag from './RunStatusTag.vue'
import EvidenceScreenshot from './EvidenceScreenshot.vue'
import {
  formatDateTime,
  formatDuration,
  formatSteps,
  formatTokens,
  isTerminalStatus,
  pickResultSummary,
  prettyJson,
} from '../presentation'
import { runFailMessage } from '../errorMessages'

const props = withDefaults(
  defineProps<{
    task: TaskDetail | null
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

const hasResult = computed(() => props.run !== null && props.run.result !== null && props.run.result !== undefined)

const summary = computed(() => (props.run ? pickResultSummary(props.run.result) : ''))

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
  type: 'success' | 'warning' | 'error' | 'info'
  title: string
  description: string
}

const outcome = computed<Outcome | null>(() => {
  const r = props.run
  if (!r) return null
  if (r.status === 'SUCCEEDED') {
    return { type: 'success', title: '任务成功完成', description: 'Agent 已结束执行并产出结果。' }
  }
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
  if (r.status === 'WAITING_CONFIG') {
    return {
      type: 'warning',
      title: '运行配置不可用，请重选后重新发起 run',
      description: '当前 run 无法继续，也不会自动更新配置；请到 Profile 页处理登录态，再重新提交一个新任务。',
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
  gap: 14px;
}
.result-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px 12px;
}
.result-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.result-sub {
  font-size: 12px;
  color: #909399;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.result-empty {
  padding: 18px 12px;
  text-align: center;
  font-size: 13px;
  color: #909399;
  background: #fafafa;
  border: 1px dashed #e4e7ed;
  border-radius: 8px;
}
.result-running {
  font-size: 13px;
  line-height: 1.6;
  color: #909399;
}
.result-alert {
  margin-bottom: 2px;
}
.result-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.result-block-title {
  font-size: 14px;
  font-weight: 600;
  color: #303133;
}
.result-summary {
  margin: 0;
  padding: 10px 12px;
  font-size: 14px;
  line-height: 1.65;
  color: #303133;
  white-space: pre-wrap;
  word-break: break-word;
  background: #f5faff;
  border: 1px solid #d9ecff;
  border-radius: 8px;
}
.result-json {
  font-size: 12px;
  color: #606266;
}
.result-json summary {
  cursor: pointer;
  color: #409eff;
  user-select: none;
}
.result-pre {
  margin: 8px 0 0;
  padding: 10px 12px;
  max-height: 260px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.55;
  color: #303133;
  background: #fafafa;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  white-space: pre-wrap;
  word-break: break-word;
}
.result-metrics {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
  gap: 10px 16px;
  padding: 12px 14px;
  background: #fafbfc;
  border: 1px solid #eef0f3;
  border-radius: 8px;
}
.metric {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}
.metric-wide {
  grid-column: span 2;
}
@media (max-width: 640px) {
  .metric-wide {
    grid-column: span 1;
  }
}
.metric-label {
  font-size: 12px;
  color: #909399;
}
.metric-value {
  font-size: 13px;
  line-height: 1.55;
  color: #303133;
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
  margin-left: 6px;
  padding: 1px 8px;
  font-size: 12px;
  font-weight: 400;
  color: #606266;
  background: #f0f2f5;
  border-radius: 10px;
}
.evidence-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 12px;
}
.evidence-tip {
  font-size: 12px;
  line-height: 1.6;
  color: #e6a23c;
}
</style>
