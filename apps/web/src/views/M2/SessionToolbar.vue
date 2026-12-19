<template>
  <div class="m2-toolbar">
    <el-button type="primary" @click="open">新建会话</el-button>

    <el-dialog
      v-model="visible"
      title="新建浏览器会话"
      width="640px"
      :close-on-click-modal="false"
      @closed="reset"
    >
      <el-form label-width="110px" label-position="right" :disabled="submitting">
        <el-form-item label="视口">
          <el-radio-group v-model="viewportPreset">
            <el-radio-button value="1280x720">1280 × 720</el-radio-button>
            <el-radio-button value="1920x1080">1920 × 1080</el-radio-button>
            <el-radio-button value="custom">自定义</el-radio-button>
          </el-radio-group>
          <div v-if="viewportPreset === 'custom'" class="custom-viewport">
            <el-input-number v-model="customWidth" :min="1" :step="10" controls-position="right" />
            <span class="times">×</span>
            <el-input-number v-model="customHeight" :min="1" :step="10" controls-position="right" />
          </div>
        </el-form-item>

        <el-form-item label="空闲回收">
          <el-input-number
            v-model="idleTimeoutSeconds"
            :min="60"
            :max="3600"
            :step="60"
            controls-position="right"
            class="w-160"
          />
          <span class="unit">秒</span>
          <div class="hint">
            只统计<strong>操作</strong>（执行动作 / 键鼠 / 转让控制权 / 存证），光看画面不算。
            到期服务端直接转停止，之后所有接口返 404。
          </div>
        </el-form-item>

        <el-form-item label="录像">
          <el-switch v-model="recordingEnabled" />
          <template v-if="recordingEnabled">
            <span class="unit">关键帧</span>
            <el-select v-model="recordingFps" class="w-120">
              <el-option v-for="fps in [2, 5, 10]" :key="fps" :label="`${fps} fps`" :value="fps" />
            </el-select>
            <div class="hint">
              一期只有关键帧 + 事件时间轴。推流帧率与这个无关，是固定 15fps 的实时通道。
            </div>
          </template>
        </el-form-item>

        <el-form-item label="用途">
          <el-radio-group v-model="purpose">
            <el-radio value="run">执行任务</el-radio>
            <el-radio value="verify">验证登录态</el-radio>
          </el-radio-group>
          <div class="hint">
            「验证登录态」是 M6 校验 Profile 的唯一通道；即使不填 Profile 也能选，
            契约明确不许因为它为空而拒绝。
          </div>
        </el-form-item>

        <el-form-item label="Profile 引用">
          <el-input
            v-model="profileRef"
            placeholder="可留空（匿名会话）。形如 prf_xxx@v1"
            maxlength="96"
            clearable
            class="w-full"
          />
          <div class="hint">
            留空就是不带头像的全新浏览器。填了才会带着登录态起来——
            这里只存引用，明文从来不经 M2 的手。
          </div>
        </el-form-item>

        <el-form-item label="业务标识">
          <el-input
            v-model="correlationId"
            placeholder="可留空。M3 一般传自己的 runId，方便回头查"
            maxlength="64"
            clearable
            class="w-full"
          />
        </el-form-item>
      </el-form>

      <el-alert
        v-if="error"
        :title="error"
        type="error"
        :closable="false"
        show-icon
        class="m2-alert"
      />

      <template #footer>
        <el-button @click="visible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { createSession, readableError } from './api'
import type { SessionResponse } from '@contracts/types'

/**
 * 新建会话（详细设计 §7 的 SessionToolbar）。
 *
 * 为什么所有字段都给了默认值：这一页是给人和演示用的，进来说"建一个"就该能建成。
 * 但每个默认值都得在界面上写清它的含义——尤其「空闲回收」和「用途」，
 * 这两个是验收时最容易被追问"为什么 10 分钟就没了"的地方。
 *
 * 不做的：allowedDomains（导航白名单由 M3 按任务传，人工点两下用不上）、
 * 批量创建（一期没有这个需求，多会话靠多点几次）。
 */
const emit = defineEmits<{ created: [session: SessionResponse] }>()

const visible = ref(false)
const submitting = ref(false)
const error = ref('')

const viewportPreset = ref<'1280x720' | '1920x1080' | 'custom'>('1280x720')
const customWidth = ref(1280)
const customHeight = ref(720)
const idleTimeoutSeconds = ref(600)
const recordingEnabled = ref(true)
const recordingFps = ref(2)
const purpose = ref<'run' | 'verify'>('run')
const profileRef = ref('')
const correlationId = ref('')

/** 契约 pattern：^prf_[A-Za-z0-9_]+@v[1-9][0-9]*$。前端先挡一道，省一次 400 往返。 */
const PROFILE_REF_PATTERN = /^prf_[A-Za-z0-9_]+@v[1-9][0-9]*$/

const viewport = computed(() => {
  if (viewportPreset.value === '1280x720') {
    return { width: 1280, height: 720 }
  }
  if (viewportPreset.value === '1920x1080') {
    return { width: 1920, height: 1080 }
  }
  return { width: customWidth.value, height: customHeight.value }
})

function open(): void {
  visible.value = true
}

function reset(): void {
  error.value = ''
  submitting.value = false
}

async function submit(): Promise<void> {
  error.value = ''

  const ref = profileRef.value.trim()
  if (ref && !PROFILE_REF_PATTERN.test(ref)) {
    error.value = 'Profile 引用的格式是 prf_<id>@v<版本号>，例如 prf_abc123@v1。'
    return
  }

  submitting.value = true
  try {
    const session = await createSession({
      viewport: viewport.value,
      idleTimeoutSeconds: idleTimeoutSeconds.value,
      recording: recordingEnabled.value
        ? { enabled: true, mode: 'KEYFRAMES', fps: recordingFps.value }
        : { enabled: false },
      purpose: purpose.value,
      // 空串不发：契约里这几个字段是「没传就没有」，发空串等于传了一个非法值。
      ...(ref ? { profileRef: ref } : {}),
      ...(correlationId.value.trim() ? { correlationId: correlationId.value.trim() } : {}),
    })

    visible.value = false
    ElMessage.success(
      session.status === 'READY'
        ? `会话已就绪：${session.sessionId.slice(0, 8)}`
        : `已提交创建：${session.sessionId.slice(0, 8)}（${session.status}）`,
    )
    emit('created', session)
  } catch (reason) {
    error.value = readableError(reason)
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.m2-toolbar {
  display: inline-flex;
}

.custom-viewport {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}

.times {
  color: #909399;
}

.w-120 {
  width: 120px;
  margin-left: 8px;
}

.w-160 {
  width: 160px;
}

.w-full {
  width: 100%;
}

.unit {
  margin-left: 8px;
  color: #606266;
  font-size: 13px;
}

.hint {
  width: 100%;
  margin-top: 4px;
  color: #a8abb2;
  font-size: 12px;
  line-height: 1.6;
}

.m2-alert {
  margin-top: 4px;
}
</style>
