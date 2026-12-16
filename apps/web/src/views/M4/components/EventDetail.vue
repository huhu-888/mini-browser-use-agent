<template>
  <el-card class="detail-card" shadow="never">
    <template #header>
      <div class="card-header">
        <span>事件详情</span>
        <el-tag v-if="event" size="small">#{{ event.seq }}</el-tag>
      </div>
    </template>

    <el-empty v-if="!event" description="选择一条事件查看详情" />
    <template v-else>
      <el-descriptions :column="1" size="small" border>
        <el-descriptions-item label="类型">{{ event.type }}</el-descriptions-item>
        <el-descriptions-item label="步骤">{{ event.step ?? 'Run 级事件' }}</el-descriptions-item>
        <el-descriptions-item label="动作">{{ event.action ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ event.status ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="执行方">{{ event.actor }}</el-descriptions-item>
        <el-descriptions-item label="录制偏移">
          {{ frameOffset == null ? '—' : formatOffset(frameOffset) }}
        </el-descriptions-item>
        <el-descriptions-item label="错误">
          {{ event.errorCode ?? '—' }}
        </el-descriptions-item>
        <el-descriptions-item label="错误说明">
          {{ event.errorMessage ?? '—' }}
        </el-descriptions-item>
        <el-descriptions-item label="证据帧">
          {{ artifact?.fileName ?? event.screenshotKey ?? '—' }}
        </el-descriptions-item>
      </el-descriptions>

      <div class="evidence-title">证据截图</div>
      <div class="evidence-preview">
        <el-skeleton v-if="artifactLoading" animated :rows="3" />
        <el-image
          v-else-if="artifactUrl"
          :src="artifactUrl"
          :preview-src-list="[artifactUrl]"
          fit="contain"
          preview-teleported
          class="evidence-image"
          @error="artifactError = '证据截图无法显示'"
        />
        <div v-else class="evidence-empty" :class="{ error: artifactError }">
          {{ artifactError || evidenceText }}
        </div>
      </div>

      <div class="payload-title">payload</div>
      <pre class="payload">{{ payloadText }}</pre>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { RunArtifact, TaskEvent } from '@contracts/types'
import { formatOffset, getArtifactBlob, readableError } from '../api'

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

const artifactUrl = ref<string | null>(null)
const artifactLoading = ref(false)
const artifactError = ref('')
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
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.payload-title {
  margin: 16px 0 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.evidence-title {
  margin: 16px 0 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.evidence-preview {
  display: grid;
  min-height: 140px;
  place-items: center;
  overflow: hidden;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}

.evidence-image {
  width: 100%;
  height: 180px;
}

.evidence-empty {
  padding: 20px 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  text-align: center;
}

.evidence-empty.error {
  color: var(--el-color-danger);
}

.payload {
  max-height: 240px;
  margin: 0;
  padding: 12px;
  overflow: auto;
  border-radius: 6px;
  background: #111827;
  color: #d1d5db;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
