<template>
  <div class="profile-selector">
    <div class="profile-head">
      <el-radio-group :model-value="modelValue.mode" :disabled="disabled" @update:model-value="onModeChange">
        <el-radio-button label="none">不使用 Profile</el-radio-button>
        <el-radio-button label="select">从当前项目选择</el-radio-button>
        <el-radio-button label="manual">手填 ID + 版本</el-radio-button>
      </el-radio-group>
      <div class="profile-head-links">
        <el-button v-if="modelValue.mode === 'select'" size="small" text :disabled="disabled || loading" @click="emit('refresh')">
          {{ loading ? '加载中…' : '刷新列表' }}
        </el-button>
        <router-link to="/profiles" class="profile-link">管理 Profile →</router-link>
      </div>
    </div>

    <!-- 不使用 Profile -->
    <div v-if="modelValue.mode === 'none'" class="profile-hint">
      不携带登录态（匿名运行）。若目标站点需要登录，请选择或手填 Profile。
    </div>

    <!-- 从当前项目列表选择 -->
    <div v-else-if="modelValue.mode === 'select'" class="profile-panel">
      <el-alert
        v-if="loadError"
        type="error"
        :closable="false"
        show-icon
        :title="`Profile 列表加载失败：${loadError}`"
      >
        <template #default>
          <el-button size="small" text @click="emit('refresh')">重试</el-button>
          <span class="profile-alert-tip">也可以先切换为「手填 ID + 版本」继续。</span>
        </template>
      </el-alert>
      <el-select
        :model-value="selectedKey"
        filterable
        clearable
        :loading="loading"
        :disabled="disabled"
        :placeholder="loading ? '正在加载当前项目的 Profile…' : selectPlaceholder"
        class="profile-select"
        @update:model-value="onSelectKey"
      >
        <el-option
          v-for="opt in options"
          :key="opt.key"
          :label="opt.label"
          :value="opt.key"
          :disabled="opt.disabled"
        />
      </el-select>
      <div v-if="!loading && !loadError && profiles.length === 0" class="profile-hint">
        当前项目还没有 Profile，请先到
        <router-link to="/profiles" class="profile-link-inline">Profile 页</router-link>
        创建并验证，或改用「手填 ID + 版本」。
      </div>
      <div v-else-if="selectedOption && selectedOption.disabled" class="profile-warn">
        {{ selectedOption.reason }}
      </div>
      <div v-else-if="selectedOption" class="profile-hint">
        将使用 {{ selectedOption.profileId }} 的版本快照 v{{ selectedOption.version }}（{{
          profileStatusText(selectedOption.status)
        }}）。版本为提交时的快照，之后 Profile 升级不会影响本次 run。
      </div>
      <div v-if="errors.profileId" class="profile-error">{{ errors.profileId }}</div>
    </div>

    <!-- 手填 ID + 版本 -->
    <div v-else class="profile-panel">
      <div class="profile-manual-grid">
        <div class="profile-manual-field">
          <label class="profile-manual-label" for="m3-profile-id">Profile ID</label>
          <el-input
            id="m3-profile-id"
            :model-value="modelValue.profileId"
            placeholder="prof_xxx"
            :maxlength="PROFILE_ID_MAX"
            clearable
            :disabled="disabled"
            @update:model-value="onManualIdInput"
          />
        </div>
        <div class="profile-manual-field">
          <label class="profile-manual-label" for="m3-profile-version">Profile 版本</label>
          <el-input
            id="m3-profile-version"
            :model-value="versionText"
            type="number"
            :min="1"
            step="1"
            placeholder="例如 1"
            :disabled="disabled"
            @update:model-value="onManualVersionInput"
          />
        </div>
      </div>
      <div class="profile-hint">
        手填无法校验登录态状态；Backend 会按指定版本创建会话，版本不存在或状态不满足时提交会返回对应错误。
      </div>
    </div>

    <!-- 校验错误 -->
    <div v-if="errors.profileId && modelValue.mode !== 'select'" class="profile-error">{{ errors.profileId }}</div>
    <div v-if="errors.profileVersion && modelValue.mode !== 'none'" class="profile-error">{{ errors.profileVersion }}</div>
    <div v-if="errors.form" class="profile-error">{{ errors.form }}</div>

    <div class="profile-note">
      Profile 只在创建任务时作为版本快照生效；运行中若提示登录态/版本问题，需要重选后重新发起 run。
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { ProfileMeta } from '@contracts/types'
import {
  PROFILE_ID_MAX,
  buildProfileOptions,
  profileStatusText,
  type ProfileChoice,
  type ProfileErrors,
  type ProfileMode,
} from '../profileSelection'

const props = withDefaults(
  defineProps<{
    modelValue: ProfileChoice
    /** 当前项目已加载的 Profile 列表。 */
    profiles: ProfileMeta[]
    loading?: boolean
    loadError?: string
    disabled?: boolean
    externalErrors?: ProfileErrors
  }>(),
  { loading: false, loadError: '', disabled: false, externalErrors: () => ({}) },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: ProfileChoice): void
  (e: 'refresh'): void
}>()

const options = computed(() => buildProfileOptions(props.profiles))

const selectedOption = computed(() => {
  if (props.modelValue.mode !== 'select' || !props.modelValue.profileId || props.modelValue.profileVersion === null) return null
  return (
    options.value.find((o) => o.profileId === props.modelValue.profileId && o.version === props.modelValue.profileVersion) ?? null
  )
})

const selectedKey = computed(() => {
  const c = props.modelValue
  if (c.mode !== 'select' || !c.profileId || c.profileVersion === null) return ''
  return `${c.profileId}@${c.profileVersion}`
})

const selectPlaceholder = computed(() =>
  options.value.length > 0 ? '请选择 Profile 及其当前版本' : '当前项目暂无可选 Profile',
)

const versionText = computed(() =>
  props.modelValue.profileVersion === null || props.modelValue.profileVersion === undefined ? '' : String(props.modelValue.profileVersion),
)

const errors = computed<ProfileErrors>(() => props.externalErrors ?? {})

function onModeChange(mode: ProfileMode | string | number | boolean | undefined): void {
  const nextMode: ProfileMode = mode === 'select' || mode === 'manual' ? mode : 'none'
  if (nextMode === props.modelValue.mode) return
  if (nextMode === 'none') {
    emit('update:modelValue', { mode: 'none', profileId: '', profileVersion: null })
  } else if (nextMode === 'select') {
    emit('update:modelValue', { mode: 'select', profileId: '', profileVersion: null })
  } else {
    emit('update:modelValue', {
      mode: 'manual',
      profileId: props.modelValue.profileId,
      profileVersion: props.modelValue.profileVersion,
    })
  }
}

function onSelectKey(key: string | undefined | null): void {
  const text = key ? String(key) : ''
  if (!text) {
    emit('update:modelValue', { mode: 'select', profileId: '', profileVersion: null })
    return
  }
  const found = options.value.find((o) => o.key === text)
  if (!found) return
  emit('update:modelValue', { mode: 'select', profileId: found.profileId, profileVersion: found.version })
}

function onManualIdInput(raw: unknown): void {
  emit('update:modelValue', {
    mode: 'manual',
    profileId: raw === null || raw === undefined ? '' : String(raw),
    profileVersion: props.modelValue.profileVersion,
  })
}

function onManualVersionInput(raw: unknown): void {
  let version: number | null = null
  if (raw !== null && raw !== undefined && String(raw).trim() !== '') {
    const num = Number(String(raw).trim())
    version = Number.isFinite(num) ? num : null
  }
  emit('update:modelValue', {
    mode: 'manual',
    profileId: props.modelValue.profileId,
    profileVersion: version,
  })
}
</script>

<style scoped>
.profile-selector {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.profile-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.profile-head-links {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.profile-link,
.profile-link-inline {
  color: #409eff;
  text-decoration: none;
}
.profile-link:hover,
.profile-link-inline:hover {
  text-decoration: underline;
}
.profile-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.profile-select {
  width: 100%;
  max-width: 560px;
}
.profile-manual-grid {
  display: grid;
  grid-template-columns: minmax(220px, 1.4fr) minmax(140px, 1fr);
  gap: 12px;
  max-width: 560px;
}
@media (max-width: 640px) {
  .profile-manual-grid {
    grid-template-columns: 1fr;
  }
}
.profile-manual-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.profile-manual-label {
  font-size: 13px;
  color: #303133;
}
.profile-hint {
  font-size: 12px;
  line-height: 1.6;
  color: #909399;
}
.profile-warn {
  font-size: 12px;
  line-height: 1.6;
  color: #e6a23c;
}
.profile-error {
  font-size: 12px;
  line-height: 1.6;
  color: #f56c6c;
}
.profile-note {
  font-size: 12px;
  line-height: 1.6;
  color: #a8abb2;
}
.profile-alert-tip {
  margin-left: 8px;
  font-size: 12px;
  color: #909399;
}
</style>
