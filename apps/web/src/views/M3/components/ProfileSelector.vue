<template>
  <div class="profile-selector">
    <div class="profile-head">
      <el-radio-group :model-value="modelValue.mode" :disabled="disabled" @update:model-value="onModeChange">
        <el-radio-button value="none">匿名访问</el-radio-button>
        <el-radio-button value="select">项目档案</el-radio-button>
        <el-radio-button value="manual">手工填写</el-radio-button>
      </el-radio-group>
      <div class="profile-head-links">
        <el-button v-if="modelValue.mode === 'select'" size="small" text :disabled="disabled || loading" @click="emit('refresh')">
          {{ loading ? '加载中…' : '刷新列表' }}
        </el-button>
        <router-link to="/profiles" class="profile-link">管理登录档案 →</router-link>
      </div>
    </div>
    <div v-if="modelValue.mode === 'none'" class="profile-hint">需要登录时，请选择已验证的档案。</div>
    <div v-else-if="modelValue.mode === 'select'" class="profile-panel">
      <el-alert v-if="loadError" type="error" :closable="false" show-icon :title="`Profile 列表加载失败：${loadError}`">
        <template #default>
          <el-button size="small" text @click="emit('refresh')">重试</el-button>
          <span class="profile-alert-tip">也可以先切换为「手填 ID + 版本」继续。</span>
        </template>
      </el-alert>
      <el-select :model-value="selectedKey" filterable clearable :loading="loading" :disabled="disabled"
        :placeholder="loading ? '正在加载当前项目的 Profile…' : selectPlaceholder" class="profile-select"
        @update:model-value="onSelectKey">
        <el-option v-for="opt in options" :key="opt.key" :label="opt.label" :value="opt.key" :disabled="opt.disabled" />
      </el-select>
      <div v-if="!loading && !loadError && profiles.length === 0" class="profile-hint">
        当前项目还没有 Profile，请先到
        <router-link to="/profiles" class="profile-link-inline">Profile 页</router-link>
        创建并验证，或改用「手填 ID + 版本」。
      </div>
      <div v-else-if="selectedOption && selectedOption.disabled" class="profile-warn">{{ selectedOption.reason }}</div>
      <div v-else-if="selectedOption" class="profile-hint">
        将使用 {{ selectedOption.profileId }} 的版本快照 v{{ selectedOption.version }}（{{
          profileStatusText(selectedOption.status)
        }}）。版本为提交时的快照，之后 Profile 升级不会影响本次 run。
      </div>
      <div v-if="errors.profileId" class="profile-error">{{ errors.profileId }}</div>
    </div>
    <div v-else class="profile-panel">
      <div class="profile-manual-grid">
        <div class="profile-manual-field">
          <label class="profile-manual-label" for="m3-profile-id">Profile ID</label>
          <el-input id="m3-profile-id" :model-value="modelValue.profileId" placeholder="prof_xxx"
            :maxlength="PROFILE_ID_MAX" clearable :disabled="disabled" @update:model-value="onManualIdInput" />
        </div>
        <div class="profile-manual-field">
          <label class="profile-manual-label" for="m3-profile-version">Profile 版本</label>
          <el-input id="m3-profile-version" :model-value="versionText" type="number" :min="1" step="1"
            placeholder="例如 1" :disabled="disabled" @update:model-value="onManualVersionInput" />
        </div>
      </div>
      <div class="profile-hint"> 手填无法校验登录态状态；Backend 会按指定版本创建会话，版本不存在或状态不满足时提交会返回对应错误。 </div>
    </div>
    <div v-if="errors.profileId && modelValue.mode !== 'select'" class="profile-error">{{ errors.profileId }}</div>
    <div v-if="errors.profileVersion && modelValue.mode !== 'none'" class="profile-error">{{ errors.profileVersion }}</div>
    <div v-if="errors.form" class="profile-error">{{ errors.form }}</div>
    <div v-if="modelValue.mode !== 'none'" class="profile-note"> 登录档案按创建时的版本使用。档案失效后需重新发起任务。 </div>
  </div>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import type { ProfileMeta } from '@contracts/types'
import {
  PROFILE_ID_MAX, buildProfileOptions, profileStatusText, type ProfileChoice, type ProfileErrors, type ProfileMode,
} from '../profileSelection'
const props = withDefaults(defineProps<{ modelValue: ProfileChoice; profiles: ProfileMeta[]; loading?: boolean; loadError?: string;
  disabled?: boolean; externalErrors?: ProfileErrors }>(), { loading: false, loadError: '', disabled: false, externalErrors: () => ({}) })
const emit = defineEmits<{ (e: 'update:modelValue', value: ProfileChoice): void; (e: 'refresh'): void }>()
const options = computed(() => buildProfileOptions(props.profiles))
const selectedKey = computed(() => {
  const { mode, profileId, profileVersion } = props.modelValue
  return mode === 'select' && profileId && profileVersion !== null ? profileId + '@' + profileVersion : ''
})
const selectedOption = computed(() => options.value.find(o => o.key === selectedKey.value) ?? null)
const selectPlaceholder = computed(() => options.value.length > 0 ? '请选择 Profile 及其当前版本' : '当前项目暂无可选 Profile')
const versionText = computed(() => String(props.modelValue.profileVersion ?? ''))
const errors = computed<ProfileErrors>(() => props.externalErrors ?? {})
function pick(mode: ProfileMode, profileId = '', profileVersion: number | null = null) {
  emit('update:modelValue', { mode, profileId, profileVersion })
}
function onModeChange(raw: unknown) {
  const mode = raw === 'manual' || raw === 'select' ? raw : 'none'
  if (mode === props.modelValue.mode) return
  if (mode === 'manual') pick(mode, props.modelValue.profileId, props.modelValue.profileVersion)
  else pick(mode)
}
function onSelectKey(key?: string | null) {
  if (!key) return pick('select')
  const item = options.value.find(o => o.key === key)
  if (item) pick('select', item.profileId, item.version)
}
function onManualIdInput(raw: unknown) { pick('manual', String(raw ?? ''), props.modelValue.profileVersion) }
function onManualVersionInput(raw: unknown) {
  const text = String(raw ?? '').trim(), version = Number(text)
  pick('manual', props.modelValue.profileId, text && Number.isFinite(version) ? version : null)
}
</script>
<style scoped>
.profile-selector { display: flex; flex-direction: column; gap: 10px; min-width: 0; }
.profile-head { display: grid; gap: 8px; min-width: 0; }
.profile-head :deep(.el-radio-group) { display: flex; width: 100%; min-width: 0; gap: 2px; padding: 3px; border-radius: 13px; background: var(--soft); }
.profile-head :deep(.el-radio-button) { flex: 1 1 0; min-width: 0; }
.profile-head :deep(.el-radio-button__inner) { display: flex; align-items: center; justify-content: center; width: 100%; min-height: 34px;
  padding: 0 4px !important; border: 0 !important; border-radius: 10px !important; background: transparent !important; box-shadow: none !important;
  color: var(--muted) !important; font-size: 13px; font-weight: 550; line-height: 1; white-space: nowrap;
  transition: background-color 0.18s ease, color 0.18s ease, box-shadow 0.18s ease; }
.profile-head :deep(.el-radio-button__original-radio:checked + .el-radio-button__inner), .profile-head :deep(.el-radio-button.is-active .el-radio-button__inner) { background: var(--paper) !important;
  color: var(--ink) !important; box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08), 0 0 0 0.5px rgba(0, 0, 0, 0.04) !important; }
.profile-head :deep(.el-radio-button__original-radio:focus-visible + .el-radio-button__inner) { outline: 3px solid color-mix(in srgb, var(--action) 64%, transparent);
  outline-offset: 2px; }
.profile-head :deep(.el-radio-button.is-disabled .el-radio-button__inner) { opacity: 0.55; cursor: not-allowed; }
.profile-head-links { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 4px 10px; min-height: 24px; font-size: 12.5px; }
.profile-head-links .el-button { margin: 0; min-height: 30px; padding: 0 8px; border-radius: var(--radius-pill); color: var(--muted); font-size: 12.5px;
  font-weight: 500; }
.profile-head-links .el-button:hover:not(.is-disabled) { background: var(--hover); color: var(--ink); }
.profile-link, .profile-link-inline { color: var(--action-text); font-weight: 500; text-decoration: none; }
.profile-link:hover, .profile-link-inline:hover { text-decoration: underline; text-underline-offset: 3px; }
.profile-panel { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.profile-panel :deep(.el-alert) { margin: 0; }
.profile-select { width: 100%; }
.profile-select :deep(.el-select__wrapper) { min-height: 38px; border-radius: 11px; }
.profile-manual-grid { display: grid; grid-template-columns: minmax(0, 1fr) 96px; gap: 10px; min-width: 0; }
.profile-manual-field { display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.profile-manual-label { color: var(--ink); font-size: 12.5px; font-weight: 500; line-height: 1.4; letter-spacing: -0.005em; }
.profile-manual-field :deep(.el-input__wrapper) { min-height: 38px; padding-inline: 10px; border-radius: 11px; }
.profile-hint, .profile-note { margin: 0; color: var(--muted); font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.profile-warn { color: var(--el-color-warning); font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.profile-error { color: var(--el-color-danger); font-size: 12px; line-height: 1.55; overflow-wrap: anywhere; }
.profile-alert-tip { margin-left: 4px; color: var(--muted); font-size: 12px; }
@media (max-width: 700px) {
  .profile-head :deep(.el-radio-button__inner) { min-height: 42px; font-size: 13px; }
  .profile-select :deep(.el-select__wrapper), .profile-manual-field :deep(.el-input__wrapper) { min-height: 44px; }
  .profile-manual-field :deep(.el-input__inner) { font-size: 16px; }
  .profile-head-links { font-size: 13px; }
  .profile-head-links .el-button { min-height: 36px; }
}
@media (prefers-reduced-motion: reduce) { .profile-head :deep(.el-radio-button__inner) { transition: none; } }
</style>
