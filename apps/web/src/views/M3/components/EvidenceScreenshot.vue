<template>
  <div class="evidence-shot">
    <div v-if="previewUrl !== undefined" class="shot-bar">
      <span>
        <el-icon><Camera /></el-icon>
        {{ label }}
        <time v-if="ts" :title="formatDateTime(ts)">{{ formatClock(ts) }}</time>
      </span>
      <span v-if="site" class="address" :title="'起始站点 · ' + site">
        <el-icon><Location /></el-icon>
        <bdi>{{ site }}</bdi>
      </span>
      <div v-if="objectUrl" class="shot-controls">
        <a :href="objectUrl" :download="downloadName" title="下载截图" aria-label="下载截图">
          <el-icon><Download /></el-icon>
        </a>
        <button title="新窗口查看" aria-label="新窗口查看" @click="openPreview">
          <el-icon><FullScreen /></el-icon>
        </button>
      </div>
    </div>
    <div class="shot-stage" :style="{ aspectRatio: ratio }">
      <template v-if="objectUrl">
        <img :src="objectUrl" :alt="label || `证据截图 seq ${seq}`" class="shot-img" @click="openPreview" />
      </template>
      <div v-else-if="loading" class="shot-placeholder">正在加载截图…</div>
      <div v-else class="shot-placeholder shot-placeholder--error">
        <span>{{ errorText || '截图加载失败' }}</span>
        <el-button size="small" text type="primary" :disabled="loading" @click="load">重试</el-button>
      </div>
    </div>
    <div v-if="previewUrl === undefined" class="shot-meta">
      <div class="shot-title-line">
        <span class="shot-title">{{ label }}</span>
        <span v-if="sizeText" class="shot-size">{{ sizeText }}</span>
      </div>
      <div class="shot-sub">
        <span>seq {{ seq }}</span>
        <span v-if="dimensionText">· {{ dimensionText }}</span>
        <span v-if="formatDateTime(ts)">· {{ formatDateTime(ts) }}</span>
      </div>
      <div class="shot-actions">
        <el-button v-if="objectUrl" size="small" text type="primary" @click="openPreview">新窗口查看</el-button>
        <a v-if="objectUrl" class="shot-download" :href="objectUrl" :download="downloadName">下载截图</a>
        <el-button v-if="errorText" size="small" text type="primary" @click="load">重新加载</el-button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { Camera, Download, FullScreen, Location } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isAbortError } from '@/api/m3/http'
import { fetchArtifactBlob } from '@/api/m3/artifacts'
import { apiErrorMessage } from '../errorMessages'
import { formatClock, formatDateTime } from '../presentation'

const props = withDefaults(
  defineProps<{
    runId: string
    seq: number
    /** 契约给出的 /api/runs/{runId}/artifacts/content?seq=N；缺省时按 runId/seq 拼接。 */
    contentPath?: string
    previewUrl?: string
    label?: string
    fileName?: string
    sizeBytes?: number
    width?: number
    height?: number
    ts?: number
  }>(),
  {
    contentPath: '',
    label: '',
    fileName: '',
    sizeBytes: 0,
    width: 0,
    height: 0,
    ts: 0,
  },
)

// 截图可能已跳转到其他网址，只标注任务的起始站点，避免展示查询参数。
const site = computed(() => {
  try {
    return props.previewUrl ? new URL(props.previewUrl).host : ''
  } catch {
    return ''
  }
})
const objectUrl = ref<string | null>(null)
const loading = ref(false)
const errorText = ref('')
let controller: AbortController | null = null
let loadToken = 0

const displayLabel = computed(() => props.label || `证据截图 #${props.seq}`)

const ratio = computed(() => {
  if (props.width > 0 && props.height > 0) return `${props.width} / ${props.height}`
  return '16 / 9'
})

const sizeText = computed(() => {
  if (!props.sizeBytes || props.sizeBytes <= 0) return ''
  if (props.sizeBytes < 1024) return `${props.sizeBytes} B`
  if (props.sizeBytes < 1024 * 1024) return `${(props.sizeBytes / 1024).toFixed(1)} KB`
  return `${(props.sizeBytes / 1024 / 1024).toFixed(2)} MB`
})

const dimensionText = computed(() =>
  props.width > 0 && props.height > 0 ? `${props.width} × ${props.height}` : '',
)

const downloadName = computed(() => props.fileName || `step-${props.seq}.jpg`)

function revoke(): void {
  if (objectUrl.value) {
    URL.revokeObjectURL(objectUrl.value)
    objectUrl.value = null
  }
}

function errorMessageOf(err: unknown): string {
  const fallback = '截图暂时无法加载，可能已过保留期或已被清理'
  return apiErrorMessage(err, fallback)
}

async function load(): Promise<void> {
  if (!props.runId) return
  const token = ++loadToken
  controller?.abort()
  const abort = new AbortController()
  controller = abort
  loading.value = true
  errorText.value = ''
  revoke()
  try {
    const path = props.contentPath || `/runs/${encodeURIComponent(props.runId)}/artifacts/content?seq=${props.seq}`
    const blob = await fetchArtifactBlob(path, abort.signal)
    if (token !== loadToken) return
    // 只接受图片；若后端错误地返回了 JSON/HTML，不把它当图片展示
    if (blob.size === 0) {
      errorText.value = '截图内容为空'
      return
    }
    objectUrl.value = URL.createObjectURL(blob)
  } catch (err) {
    if (isAbortError(err) || token !== loadToken) return
    errorText.value = errorMessageOf(err)
  } finally {
    if (token === loadToken) {
      loading.value = false
      if (controller === abort) controller = null
    }
  }
}

function openPreview(): void {
  if (!objectUrl.value) return
  window.open(objectUrl.value, '_blank', 'noopener')
}

onMounted(() => {
  void load()
})

watch(
  () => [props.runId, props.seq, props.contentPath],
  () => {
    revoke()
    void load()
  },
)

onBeforeUnmount(() => {
  loadToken += 1
  controller?.abort()
  controller = null
  revoke()
})

defineExpose({ reload: load })
</script>

<style scoped>
.evidence-shot {
  display: flex;
  flex-direction: column;
  box-shadow: var(--rim);
  border-radius: 16px;
  overflow: hidden;
  background: var(--paper);
}
.shot-stage {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--soft);
  min-height: 120px;
  overflow: hidden;
}
.shot-img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
  cursor: zoom-in;
  background: var(--soft);
}
.shot-placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 18px 12px;
  font-size: 12px;
  line-height: 1.6;
  text-align: center;
  color: var(--muted);
}
.shot-placeholder--error {
  color: var(--el-color-danger);
}
.shot-meta {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 12px 12px 10px;
}
.shot-title-line {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.shot-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
}
.shot-size {
  font-size: 12px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}
.shot-sub {
  font-size: 12px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}
.shot-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin-top: 4px;
  font-size: 12px;
}
.shot-actions .el-button {
  min-height: 34px;
  padding-inline: 8px;
  color: var(--action-text);
  font-weight: 550;
  font-size: 12px;
}
.shot-download {
  color: var(--action-text);
  font-weight: 550;
  text-decoration: none;
  padding: 8px 2px;
}
.shot-download:hover {
  text-decoration: underline;
}

.shot-bar,
.shot-bar > span:first-child,
.shot-controls,
.shot-controls > * {
  display: flex;
  align-items: center;
  gap: 6px;
}
.shot-bar {
  background: var(--alt);
  color: var(--muted);
  padding: 7px 10px 7px 12px;
  min-height: 44px;
  border-bottom: 1px solid var(--line);
  justify-content: space-between;
  font-size: 12px;
}
.shot-bar .el-icon {
  font-size: 15px;
}
.shot-bar .address {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-width: 0;
  max-width: 45%;
  flex: 1;
  background: var(--paper);
  border-radius: 999px;
  padding: 4px 10px;
  box-shadow: 0 0 0 1px var(--line);
  color: var(--muted);
  text-align: center;
  text-overflow: ellipsis;
  overflow: hidden;
  white-space: nowrap;
}
.shot-controls {
  gap: 2px;
}
.shot-controls > * {
  background: none;
  color: inherit;
  border: none;
  padding: 8px;
  cursor: pointer;
  border-radius: 999px;
}
.shot-controls > *:hover {
  background: var(--hover);
  color: var(--ink);
}
.shot-controls > *:focus-visible {
  outline: none;
  box-shadow: var(--focus-ring);
}
.shot-bar + .shot-stage {
  max-height: min(52dvh, max(210px, 100dvh - 417px));
}
@media (max-height: 790px) {
  .shot-bar {
    padding-block: 5px;
    min-height: 39px;
  }
  .shot-bar + .shot-stage {
    max-height: max(195px, 100dvh - 355px);
  }
}
.shot-bar .address {
  font-size: 12px;
  direction: ltr;
}
.shot-controls > * {
  transition: background 0.14s ease;
}
.shot-bar .address bdi {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.shot-bar .address .el-icon {
  flex: none;
  color: var(--muted);
  font-size: 13px;
}
.shot-bar time {
  margin-left: 2px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}
.shot-controls > * {
  min-width: 34px;
  min-height: 34px;
  justify-content: center;
}
.shot-bar {
  background: var(--alt);
}
@container (width < 520px) {
  .shot-bar time {
    display: none;
  }
  .shot-bar {
    gap: 6px;
    padding-inline: 9px;
  }
}
@media (max-width: 700px) {
  .shot-controls > * {
    min-width: 44px;
    min-height: 44px;
  }
  .shot-actions .el-button {
    min-height: 44px;
    padding-inline: 10px;
    font-size: 13px;
  }
  .shot-download {
    display: inline-flex;
    align-items: center;
    min-height: 44px;
    padding-inline: 6px;
    font-size: 13px;
  }
  .shot-bar {
    min-height: 46px;
  }
}
</style>
