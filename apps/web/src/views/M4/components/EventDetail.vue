<template>
  <el-card class="detail-card" shadow="never">
    <template #header>
      <div class="card-header">
        <span class="card-title">事件详情</span>
        <el-tag v-if="event" size="small">#{{ event.seq }}</el-tag>
      </div>
    </template>

    <div v-if="!event" class="empty">
      <span class="empty-mark" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">
          <rect x="4" y="4" width="16" height="16" rx="4" />
          <path d="M8 9.5h8M8 13h8M8 16.5h4.5" />
        </svg>
      </span>
      <p class="empty-text">选择一条事件查看详情</p>
    </div>

    <template v-else>
      <p class="event-headline">
        {{ eventTypeLabel(event.type) }}{{ event.action ? ' · ' + actionLabel(event.action) : '' }}
      </p>
      <p class="event-subline">
        <span :class="{ 'is-error': event.status === 'FAILED' }">{{ statusLabel }}</span>
        <span>{{ actorLabel }}</span>
      </p>

      <dl class="detail-meta">
        <div class="meta-row">
          <dt>步骤</dt>
          <dd>{{ event.step ?? 'Run 级事件' }}</dd>
        </div>
        <div class="meta-row">
          <dt>录制偏移</dt>
          <dd class="mono" :class="{ 'is-empty': frameOffset == null }">
            {{ frameOffset == null ? '—' : formatOffset(frameOffset) }}
          </dd>
        </div>
        <div class="meta-row">
          <dt>错误</dt>
          <dd class="mono" :class="event.errorCode ? 'is-error' : 'is-empty'">
            {{ event.errorCode ?? '—' }}
          </dd>
        </div>
        <div class="meta-row">
          <dt>错误说明</dt>
          <dd :class="event.errorMessage ? 'is-error' : 'is-empty'">
            {{ event.errorMessage ?? '—' }}
          </dd>
        </div>
        <div class="meta-row">
          <dt>证据帧</dt>
          <dd class="mono" :class="{ 'is-empty': !(artifact?.fileName ?? event.screenshotKey) }">
            {{ artifact?.fileName ?? event.screenshotKey ?? '—' }}
          </dd>
        </div>
      </dl>

      <div class="evidence-head">
        <div class="evidence-title">证据截图</div>
        <el-button
          v-if="artifact"
          class="download-evidence"
          size="small"
          text
          type="primary"
          :loading="downloading"
          @click="downloadEvidence"
        >
          <el-icon v-if="!downloading"><Download /></el-icon>
          <span>下载截图</span>
        </el-button>
      </div>
      <div class="evidence-preview">
        <el-skeleton v-if="artifactLoading" animated :rows="3" class="evidence-skeleton" />
        <el-image
          v-else-if="artifactUrl"
          :src="artifactUrl"
          :preview-src-list="[artifactUrl]"
          :alt="artifact?.fileName ?? '证据截图'"
          fit="contain"
          preview-teleported
          class="evidence-image"
          @error="artifactError = '证据截图无法显示'"
        />
        <div v-else class="evidence-empty" :class="{ error: artifactError }">
          <span class="evidence-empty-mark" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">
              <rect x="3" y="5" width="18" height="14" rx="3" />
              <path d="M3.5 15.5l4.6-4.2a1.6 1.6 0 0 1 2.1 0l3.2 2.9 1.7-1.5a1.6 1.6 0 0 1 2.1 0l3.3 3" />
              <circle cx="15.5" cy="9.5" r="1.1" fill="currentColor" stroke="none" />
            </svg>
          </span>
          <span>{{ artifactError || evidenceText }}</span>
        </div>
      </div>

      <details :key="event.seq" class="payload-block">
        <summary class="payload-summary">
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M9 6l6 6-6 6" />
          </svg>
          <span class="payload-title">payload</span>
          <span class="payload-meta">{{ payloadLineCount }} 行</span>
        </summary>
        <pre class="payload">{{ payloadText }}</pre>
      </details>

      <details :key="'raw-' + event.seq" class="payload-block raw-block">
        <summary class="payload-summary">
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M9 6l6 6-6 6" />
          </svg>
          <span class="payload-title">原始数据</span>
        </summary>
        <dl class="raw-list">
          <div><dt>seq</dt><dd>{{ event.seq }}</dd></div>
          <div><dt>runId</dt><dd>{{ event.runId }}</dd></div>
          <div><dt>ts</dt><dd>{{ event.ts }}</dd></div>
          <div><dt>type</dt><dd>{{ event.type }}</dd></div>
          <div><dt>step</dt><dd>{{ event.step ?? '—' }}</dd></div>
          <div><dt>action</dt><dd>{{ event.action ?? '—' }}</dd></div>
          <div><dt>status</dt><dd>{{ event.status ?? '—' }}</dd></div>
          <div><dt>actor</dt><dd>{{ event.actor }}</dd></div>
          <div><dt>errorCode</dt><dd>{{ event.errorCode ?? '—' }}</dd></div>
          <div><dt>errorMessage</dt><dd>{{ event.errorMessage ?? '—' }}</dd></div>
          <div><dt>screenshotKey</dt><dd>{{ event.screenshotKey ?? '—' }}</dd></div>
        </dl>
      </details>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Download } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import type { RunArtifact, TaskEvent } from '@contracts/types'
import { actionLabel, eventTypeLabel } from '../../M3/presentation'
import { downloadArtifact, formatOffset, getArtifactBlob, readableError } from '../api'

const props = defineProps<{
  event: TaskEvent | null
  artifact: RunArtifact | null
  frameOffset: number | null
}>()

const payloadText = computed(() => {
  if (!props.event?.payload) {
    return 'null'
  }
  return JSON.stringify(props.event.payload, null, 2)
})

const payloadLineCount = computed(() => payloadText.value.split('\n').length)

const STATUS_LABELS: Record<string, string> = {
  CREATED: '已创建',
  QUEUED: '排队中',
  RUNNING: '运行中',
  WAITING_CONFIRM: '待确认',
  WAITING_HUMAN: '人工接管中',
  WAITING_CONFIG: '需重新配置',
  SUCCEEDED: '运行已结束',
  FAILED: '已失败',
  STOPPED: '已停止',
}

const statusLabel = computed(() => {
  const status = props.event?.status
  if (!status) {
    return '状态未知'
  }
  return STATUS_LABELS[status] ?? status
})

const actorLabel = computed(() => {
  const actor = props.event?.actor
  if (actor === 'HUMAN') {
    return '人工'
  }
  if (actor === 'SYSTEM') {
    return '系统'
  }
  if (actor === 'AGENT') {
    return 'Agent'
  }
  return actor || '未知执行方'
})

const artifactUrl = ref<string | null>(null)
const artifactLoading = ref(false)
const artifactError = ref('')
const downloading = ref(false)
let loadSerial = 0

const evidenceText = computed(() => {
  if (props.artifact) {
    return '暂未加载到证据截图'
  }
  return props.event?.screenshotKey ? '证据产物未出现在 artifact 列表中' : '当前事件没有证据截图'
})

function releaseArtifactUrl(): void {
  if (artifactUrl.value) {
    URL.revokeObjectURL(artifactUrl.value)
    artifactUrl.value = null
  }
}

async function loadArtifact(): Promise<void> {
  const artifact = props.artifact
  const serial = ++loadSerial
  releaseArtifactUrl()
  artifactError.value = ''
  if (!artifact) {
    artifactLoading.value = false
    return
  }

  artifactLoading.value = true
  try {
    const blob = await getArtifactBlob(artifact)
    if (serial !== loadSerial) {
      return
    }
    artifactUrl.value = URL.createObjectURL(blob)
  } catch (reason) {
    if (serial === loadSerial) {
      artifactError.value = readableError(reason)
    }
  } finally {
    if (serial === loadSerial) {
      artifactLoading.value = false
    }
  }
}

async function downloadEvidence(): Promise<void> {
  const artifact = props.artifact
  if (!artifact || downloading.value) {
    return
  }
  downloading.value = true
  try {
    await downloadArtifact(artifact)
  } catch (reason) {
    ElMessage.error(readableError(reason))
  } finally {
    downloading.value = false
  }
}

watch(() => props.artifact?.artifactKey ?? '', () => void loadArtifact(), {
  immediate: true,
})

onBeforeUnmount(() => {
  loadSerial++
  releaseArtifactUrl()
})
</script>

<style scoped>
.detail-card {
  height: 100%;
  min-width: 0;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.card-title {
  color: var(--ink);
  font-size: 16px;
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: 0;
}

.event-headline {
  margin: 0;
  color: var(--ink);
  font-size: 15px;
  font-weight: 600;
  line-height: 1.45;
  letter-spacing: 0;
  overflow-wrap: anywhere;
}

.event-subline {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 2px 10px;
  margin: 4px 0 14px;
  color: var(--muted);
  font-size: 12.5px;
  line-height: 1.5;
}

.event-subline .is-error {
  color: var(--el-color-danger);
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 40px 16px 44px;
  text-align: center;
}

.empty-mark {
  display: grid;
  place-items: center;
  width: 44px;
  height: 44px;
  border-radius: 50%;
  background: var(--soft);
  color: var(--dim);
}

.empty-mark svg {
  width: 22px;
  height: 22px;
}

.empty-text {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.5;
}

.detail-meta {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  margin: 0;
}

.meta-row {
  display: flex;
  align-items: baseline;
  gap: 12px;
  min-width: 0;
  padding: 5px 0;
}

.meta-row dt {
  flex: 0 0 64px;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.7;
  letter-spacing: 0;
  white-space: nowrap;
}

.meta-row dd {
  flex: 1 1 auto;
  min-width: 0;
  margin: 0;
  color: var(--ink);
  font-size: 13px;
  line-height: 1.7;
  overflow-wrap: anywhere;
}

.meta-row dd.mono {
  font-family: var(--mono);
  font-size: 12px;
  letter-spacing: 0;
}

.meta-row dd.is-empty {
  color: var(--dim);
}

.meta-row dd.is-error {
  color: var(--el-color-danger);
}

.evidence-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin: 18px 0 8px;
}

.evidence-title {
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
  line-height: 1.5;
  letter-spacing: 0;
}

.download-evidence {
  flex: none;
  min-height: 28px;
  padding-inline: 4px;
  font-weight: 600;
}

.download-evidence :deep(.el-icon) {
  margin-right: 4px;
}

.evidence-preview {
  position: relative;
  display: grid;
  place-items: center;
  min-height: 140px;
  padding: 8px;
  overflow: hidden;
  border-radius: var(--radius-md);
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--line);
}

.evidence-skeleton {
  width: 100%;
  padding: 16px;
}

.evidence-image {
  width: 100%;
  height: 200px;
  overflow: hidden;
  border-radius: 10px;
  background: var(--paper);
  cursor: zoom-in;
}

.evidence-image :deep(.el-image__inner) {
  border-radius: 10px;
}

.evidence-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  width: 100%;
  min-height: 128px;
  padding: 18px 14px;
  color: var(--muted);
  font-size: 12.5px;
  line-height: 1.5;
  text-align: center;
}

.evidence-empty-mark {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  border-radius: 50%;
  background: color-mix(in srgb, var(--paper) 72%, transparent);
  color: var(--dim);
}

.evidence-empty-mark svg {
  width: 19px;
  height: 19px;
}

.evidence-empty.error {
  color: var(--el-color-danger);
}

.evidence-empty.error .evidence-empty-mark {
  background: color-mix(in srgb, var(--el-color-danger) 10%, var(--paper));
  color: var(--el-color-danger);
}

.payload-block {
  margin-top: 18px;
  padding-top: 10px;
  border-top: 1px solid var(--line);
}

.payload-summary {
  display: flex;
  align-items: center;
  gap: 6px;
  width: fit-content;
  max-width: 100%;
  min-height: 34px;
  border-radius: 8px;
  color: var(--muted);
  cursor: pointer;
  list-style: none;
  user-select: none;
}

.payload-summary::-webkit-details-marker {
  display: none;
}

.payload-summary::marker {
  content: '';
}

.payload-summary:focus-visible {
  outline: 2px solid var(--action);
  outline-offset: 2px;
}

.chevron {
  flex: none;
  width: 14px;
  height: 14px;
  color: var(--dim);
  transition: transform 0.2s var(--ease-out);
}

.payload-block[open] .chevron {
  transform: rotate(90deg);
}

.payload-title {
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
  line-height: 1.5;
  letter-spacing: 0;
  transition: color 0.16s var(--ease-out);
}

.payload-summary:hover .payload-title,
.payload-summary:hover .payload-meta {
  color: var(--ink);
}

.payload-meta {
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  line-height: 1.5;
  letter-spacing: 0;
  transition: color 0.16s var(--ease-out);
}

.payload {
  max-height: 280px;
  margin: 8px 0 0;
  padding: 14px 16px;
  overflow: auto;
  border-radius: 14px;
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--line);
  color: var(--ink);
  font-family: var(--mono);
  font-size: 12px;
  line-height: 1.65;
  letter-spacing: 0;
  white-space: pre-wrap;
  word-break: break-word;
  scrollbar-width: thin;
  scrollbar-color: color-mix(in srgb, var(--muted) 32%, transparent) transparent;
}

.raw-block {
  margin-top: 10px;
  padding-top: 0;
  border-top: 0;
}

.raw-list {
  margin: 8px 0 0;
  padding: 6px 16px;
  border-radius: 14px;
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--line);
}

.raw-list > div {
  display: flex;
  align-items: baseline;
  gap: 12px;
  padding: 6px 0;
  border-bottom: 1px solid var(--line);
}

.raw-list > div:last-child {
  border-bottom: 0;
}

.raw-list dt {
  flex: 0 0 92px;
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  line-height: 1.6;
}

.raw-list dd {
  flex: 1 1 auto;
  min-width: 0;
  margin: 0;
  color: var(--ink);
  font-family: var(--mono);
  font-size: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

@media (max-width: 700px) {
  .empty {
    padding: 28px 12px 32px;
  }

  .evidence-preview {
    padding: 6px;
    border-radius: 14px;
  }

  .download-evidence {
    min-height: 44px;
  }

  .evidence-image {
    height: 172px;
  }

  .evidence-image,
  .evidence-image :deep(.el-image__inner) {
    border-radius: 9px;
  }

  .payload-summary {
    min-height: 44px;
  }

  .raw-list {
    padding: 6px 12px;
  }

  .raw-list dt {
    flex-basis: 80px;
  }
}
</style>
