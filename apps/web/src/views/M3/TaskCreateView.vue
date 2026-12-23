<template>
  <div class="m3-page task-create-page">
    <div class="page-nav">
      <router-link :to="{ name: 'tasks' }" class="back-link">← 返回任务列表</router-link>
    </div>

    <div class="page-head">
      <h1 class="page-title">创建任务</h1>
      <p class="page-desc">
        描述目标、确认运行限制与登录态后提交。提交成功会同时创建 task 与 run，并立即进入任务详情页查看实时画面。
      </p>
    </div>

    <!-- 案例上下文 -->
    <div v-if="casesLoading" class="case-banner case-banner--loading">正在加载案例信息…</div>
    <el-alert
      v-else-if="casesError"
      type="error"
      :closable="false"
      show-icon
      :title="`案例信息加载失败：${casesError}`"
      class="case-banner-alert"
    >
      <template #default>
        <div class="alert-actions">
          <el-button size="small" @click="loadCases(true)">重试</el-button>
          <span class="alert-tip">也可以不依赖案例，直接填写目标与开始地址。</span>
        </div>
      </template>
    </el-alert>
    <el-alert
      v-else-if="caseNotFound"
      type="warning"
      :closable="false"
      show-icon
      :title="`未找到案例「${queryCaseId}」（可能已停用或被删除），已按自由创建处理`"
      class="case-banner-alert"
    />
    <div v-else-if="activeCase" class="case-banner">
      <div class="case-banner-head">
        <el-tag size="small" type="primary" effect="plain">{{ activeCase.code }}</el-tag>
        <span class="case-banner-title">{{ activeCase.title }}</span>
      </div>
      <p v-if="activeCase.description" class="case-banner-desc">{{ activeCase.description }}</p>
      <p class="case-banner-meta">
        案例目标模板中的参数占位会按下方填写的参数自动替换为目标文案，替换后仍可在目标输入框中继续修改。
        开始地址：<span class="mono">{{ activeCase.startUrl }}</span>
      </p>
    </div>

    <!-- 1. 任务信息 -->
    <section class="form-card">
      <div class="card-head">
        <h2 class="card-title">任务信息</h2>
        <span class="card-sub">目标与开始地址为必填项</span>
      </div>

      <div class="form-item">
        <label class="form-label" for="m3-create-title">任务标题<span class="optional">（可选）</span></label>
        <el-input
          id="m3-create-title"
          v-model="form.title"
          placeholder="留空时取目标前 40 字"
          maxlength="100"
          show-word-limit
          clearable
          :disabled="submitting"
        />
        <div v-if="titleError" class="field-error">{{ titleError }}</div>
      </div>

      <!-- 案例参数 -->
      <div v-if="activeCase && activeCase.params && activeCase.params.length > 0" class="form-item">
        <div class="form-label">案例参数<span class="required">*</span></div>
        <CaseParamForm
          :model-value="paramValues"
          :params="activeCase.params"
          :disabled="submitting"
          @update:model-value="onParamValuesChange"
        />
        <div v-if="paramError" class="field-error">{{ paramError }}</div>
        <div v-if="templateDirtyHint" class="template-hint">
          <span>当前目标文案与按参数默认生成的结果不同，未自动覆盖。</span>
          <el-button size="small" text type="primary" :disabled="submitting" @click="regenerateGoal">
            用当前参数重新生成目标
          </el-button>
        </div>
      </div>

      <div class="form-item">
        <label class="form-label" for="m3-create-goal">任务目标<span class="required">*</span></label>
        <div id="m3-create-goal">
          <GoalInput
            v-model="form.goal"
            placeholder="描述你希望浏览器完成的任务，越具体越好，例如：打开 https://example.com 搜索「机械键盘」，提取前 3 个商品的名称与价格"
            :rows="5"
            :maxlength="2000"
            :disabled="submitting"
            @submit="submit"
          />
        </div>
        <div v-if="goalError" class="field-error">{{ goalError }}</div>
      </div>

      <div class="form-item">
        <label class="form-label" for="m3-create-url">开始地址<span class="required">*</span></label>
        <el-input
          id="m3-create-url"
          v-model="form.startUrl"
          placeholder="https://example.com"
          clearable
          :disabled="submitting"
          @keyup.enter="submit"
        />
        <div class="field-hint">必须是 http:// 或 https:// 开头的完整网址；选择案例时会带入其默认开始地址，可按需修改。</div>
        <div v-if="startUrlError" class="field-error">{{ startUrlError }}</div>
      </div>
    </section>

    <!-- 2. 运行限制 -->
    <section class="form-card">
      <div class="card-head">
        <h2 class="card-title">运行限制</h2>
        <span class="card-sub">超过任一限制时任务会失败结束，可按需要调整</span>
      </div>
      <LimitForm v-model="limits" :disabled="submitting" :external-errors="limitErrors" />
    </section>

    <!-- 3. 登录态 Profile -->
    <section class="form-card">
      <div class="card-head">
        <h2 class="card-title">登录态 Profile</h2>
        <span class="card-sub">可选：目标站点需要登录时使用</span>
      </div>
      <ProfileSelector
        v-model="profileChoice"
        :profiles="profiles"
        :loading="profilesLoading"
        :load-error="profilesError"
        :disabled="submitting"
        :external-errors="profileErrors"
        @refresh="loadProfiles"
      />
    </section>

    <!-- 提交区 -->
    <section class="submit-bar">
      <el-alert
        v-if="submitError"
        type="error"
        :closable="false"
        show-icon
        :title="submitError"
        class="submit-alert"
      >
        <template v-if="submitErrorHint" #default>
          <div class="submit-alert-hint">{{ submitErrorHint }}</div>
        </template>
      </el-alert>
      <el-alert
        v-else-if="attempted && hasErrors"
        type="warning"
        :closable="false"
        show-icon
        title="请先修正表单中标红的问题，再提交任务"
        class="submit-alert"
      />
      <div class="submit-actions">
        <span class="submit-tip">提交成功后将跳转到任务详情页；已提交的内容不会因 400/429/403 失败而丢失，可直接修改后重试。</span>
        <div class="submit-buttons">
          <el-button :disabled="submitting" @click="goBack">取消</el-button>
          <el-button type="primary" :loading="submitting" :disabled="submitting" @click="submit">
            {{ submitting ? '正在提交…' : '提交任务' }}
          </el-button>
        </div>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CaseItem, ProfileMeta, RunTaskRequest } from '@contracts/types'
import { asApiError, isAbortError } from '@/api/m3/http'
import { listCases } from '@/api/m3/cases'
import { createRun } from '@/api/m3/runs'
import { listProfiles } from '@/views/M6/api'
import { useProject } from '@/composables/m3/useProject'
import GoalInput from './components/GoalInput.vue'
import CaseParamForm from './components/CaseParamForm.vue'
import LimitForm from './components/LimitForm.vue'
import ProfileSelector from './components/ProfileSelector.vue'
import {
  buildLimitPayload,
  defaultLimitForm,
  validateLimitForm,
  withLimits,
  type LimitFormErrors,
  type LimitFormValue,
} from './limitForm'
import {
  buildProfilePayload,
  emptyProfileChoice,
  validateProfileSelection,
  type ProfileChoice,
  type ProfileErrors,
} from './profileSelection'
import { renderGoalTemplate } from './presentation'
import { apiErrorMessage } from './errorMessages'

interface ParsedQuery {
  caseId: string
  goal: string
  startUrl: string
  title: string
  flatParams: Record<string, string>
  jsonParams: Record<string, string>
}

interface FormErrors {
  title: string
  goal: string
  startUrl: string
}

const route = useRoute()
const router = useRouter()
const { projectId } = useProject()

function queryString(value: unknown): string {
  if (Array.isArray(value)) {
    const first = value.find((v) => typeof v === 'string')
    return typeof first === 'string' ? first : ''
  }
  return typeof value === 'string' ? value : ''
}

function parseQuery(): ParsedQuery {
  const q = route.query ?? {}
  const flatParams: Record<string, string> = {}
  const reserved = ['caseId', 'goal', 'params', 'startUrl', 'title']
  for (const [key, value] of Object.entries(q)) {
    if (reserved.includes(key)) continue
    const text = queryString(value)
    if (text !== '') flatParams[key] = text
  }
  const jsonParams: Record<string, string> = {}
  const rawParams = queryString(q.params)
  if (rawParams) {
    try {
      const parsed: unknown = JSON.parse(rawParams)
      if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        for (const [key, value] of Object.entries(parsed as Record<string, unknown>)) {
          if (value !== null && value !== undefined) jsonParams[key] = String(value)
        }
      }
    } catch {
      /* params 不是合法 JSON 时忽略，参数仍可手工填写 */
    }
  }
  return {
    caseId: queryString(q.caseId).trim(),
    goal: queryString(q.goal),
    startUrl: queryString(q.startUrl).trim(),
    title: queryString(q.title),
    flatParams,
    jsonParams,
  }
}

const submitting = ref(false)
const attempted = ref(false)
const submitError = ref('')
const submitErrorHint = ref('')

// 案例
const cases = ref<CaseItem[]>([])
const casesLoaded = ref(false)
const casesLoading = ref(false)
const casesError = ref('')
const queryCaseId = ref('')
const activeCase = ref<CaseItem | null>(null)
const caseNotFound = computed(() => casesLoaded.value && queryCaseId.value !== '' && activeCase.value === null)
let casesController: AbortController | null = null
let casesSeq = 0

// 表单
const form = reactive({ title: '', goal: '', startUrl: '' })
const paramValues = ref<Record<string, string>>({})
const limits = ref<LimitFormValue>(defaultLimitForm())
const profileChoice = ref<ProfileChoice>(emptyProfileChoice())
let lastAutoGoal = ''
const templateDirtyHint = ref(false)

// Profile 列表（复用 M6 profiles 接口；X-Project-Id 由 request 自动注入）
const profiles = ref<ProfileMeta[]>([])
const profilesLoaded = ref(false)
const profilesLoading = ref(false)
const profilesError = ref('')
let profilesSeq = 0

function resetTemplateState(): void {
  lastAutoGoal = ''
  templateDirtyHint.value = false
}

function applyQueryToForm(): void {
  const parsed = parseQuery()
  queryCaseId.value = parsed.caseId
  const found: CaseItem | null = parsed.caseId ? cases.value.find((c) => c.caseId === parsed.caseId) ?? null : null
  activeCase.value = found

  resetTemplateState()
  form.title = parsed.title.slice(0, 100)
  attempted.value = false
  submitError.value = ''
  submitErrorHint.value = ''
  paramValues.value = {}
  limits.value = defaultLimitForm()
  profileChoice.value = emptyProfileChoice()

  if (found) {
    const vals: Record<string, string> = {}
    for (const p of found.params ?? []) {
      const fromQuery = parsed.flatParams[p.key] ?? parsed.jsonParams[p.key]
      vals[p.key] = fromQuery !== undefined ? fromQuery : p.defaultValue ?? ''
    }
    paramValues.value = vals
    form.startUrl = parsed.startUrl || found.startUrl || ''
    const generated = renderGoalTemplate(found.goalTemplate || '', vals)
    if (parsed.goal.trim()) {
      form.goal = parsed.goal
      lastAutoGoal = generated
      templateDirtyHint.value = generated !== '' && form.goal !== generated
    } else {
      form.goal = generated
      lastAutoGoal = generated
    }
  } else {
    form.startUrl = parsed.startUrl
    form.goal = parsed.goal
  }
}

async function loadCases(apply: boolean): Promise<void> {
  const mySeq = ++casesSeq
  casesController?.abort()
  const abort = new AbortController()
  casesController = abort
  casesLoading.value = true
  casesError.value = ''
  try {
    const res = await listCases(abort.signal)
    if (mySeq !== casesSeq) return
    cases.value = Array.isArray(res?.items) ? res.items : []
    casesLoaded.value = true
  } catch (err) {
    if (isAbortError(err) || mySeq !== casesSeq) return
    casesLoaded.value = true
    casesError.value = apiErrorMessage(err, '案例加载失败，请稍后重试')
  } finally {
    if (mySeq === casesSeq) {
      casesLoading.value = false
      if (apply) applyQueryToForm()
    }
  }
}

async function loadProfiles(): Promise<void> {
  const pid = projectId.value.trim()
  if (!pid) {
    profilesError.value = '尚未选择项目，无法加载 Profile 列表；可以改用「手填 ID + 版本」'
    return
  }
  const mySeq = ++profilesSeq
  profilesLoading.value = true
  profilesError.value = ''
  try {
    const res = await listProfiles()
    if (mySeq !== profilesSeq) return
    profiles.value = Array.isArray(res?.items) ? res.items : []
    profilesLoaded.value = true
  } catch (err) {
    if (mySeq !== profilesSeq) return
    profilesError.value = apiErrorMessage(err, 'Profile 列表加载失败，请稍后重试')
  } finally {
    if (mySeq === profilesSeq) profilesLoading.value = false
  }
}

function regenerateGoal(): void {
  const c = activeCase.value
  if (!c) return
  const generated = renderGoalTemplate(c.goalTemplate || '', paramValues.value)
  form.goal = generated
  lastAutoGoal = generated
  templateDirtyHint.value = false
}

function onParamValuesChange(next: Record<string, string>): void {
  paramValues.value = next
  const c = activeCase.value
  if (!c) return
  const generated = renderGoalTemplate(c.goalTemplate || '', next)
  const goalText = form.goal.trim()
  // 目标为空或仍是上一次模板生成的内容时，跟随参数自动更新；用户手动改过则不覆盖
  if (goalText === '' || form.goal === lastAutoGoal) {
    form.goal = generated
    lastAutoGoal = generated
    templateDirtyHint.value = false
  } else {
    templateDirtyHint.value = generated !== form.goal
  }
}

// ---------------------------------------------------------------------------
// 校验（attempted 之后实时展示）
// ---------------------------------------------------------------------------

function isValidHttpUrl(raw: string): boolean {
  if (!raw) return false
  try {
    const u = new URL(raw)
    return u.protocol === 'http:' || u.protocol === 'https:'
  } catch {
    return false
  }
}

const titleError = computed(() => {
  if (!attempted.value) return ''
  if (form.title.length > 100) return '任务标题不能超过 100 个字符'
  return ''
})

const goalError = computed(() => {
  if (!attempted.value) return ''
  const g = form.goal.trim()
  if (!g) return '请填写任务目标'
  if (g.length > 2000) return '任务目标不能超过 2000 个字符'
  if (/\{\{[^{}]*\}\}/.test(g)) return '目标中还有未替换的参数占位符，请补全下方参数或直接修改目标文案'
  return ''
})

const startUrlError = computed(() => {
  if (!attempted.value) return ''
  const raw = form.startUrl.trim()
  if (!raw) return '请填写开始地址'
  if (!isValidHttpUrl(raw)) return '开始地址必须是 http:// 或 https:// 开头的完整网址'
  return ''
})

const paramError = computed(() => {
  if (!attempted.value) return ''
  const c = activeCase.value
  if (!c || !c.params) return ''
  for (const p of c.params) {
    const value = (paramValues.value[p.key] ?? '').trim()
    if (p.required && !value) return `请填写案例参数「${p.label || p.key}」`
    if (value && p.type === 'select' && p.options && p.options.length > 0 && !p.options.includes(value)) {
      return `案例参数「${p.label || p.key}」的取值不在可选项内，请重新选择`
    }
  }
  return ''
})

const limitErrors = computed<LimitFormErrors>(() => (attempted.value ? validateLimitForm(limits.value) : {}))

const profileErrors = computed<ProfileErrors>(() => {
  if (!attempted.value) return {}
  const items = profileChoice.value.mode === 'select' && profilesLoaded.value ? profiles.value : null
  return validateProfileSelection(profileChoice.value, items)
})

const hasErrors = computed(
  () =>
    Boolean(titleError.value || goalError.value || startUrlError.value || paramError.value) ||
    Object.keys(limitErrors.value).length > 0 ||
    Object.keys(profileErrors.value).length > 0,
)

function errorSummary(err: unknown): { message: string; hint: string } {
  const apiErr = asApiError(err)
  const message = apiErrorMessage(err, '提交失败，请稍后重试')
  const status = apiErr?.status ?? 0
  const code = apiErr?.code ?? ''
  if (status === 429) {
    return { message, hint: '服务繁忙或排队已满，请稍后重试；已填写的内容不会丢失。' }
  }
  if (status === 403) {
    return { message, hint: '请确认当前账号在所选项目中有创建任务的权限，或切换到有权限的项目。' }
  }
  if (status === 400) {
    const profileCodes = ['profile-version-invalid', 'profile-not-found', 'profile-deleted', 'profile-ref-invalid']
    if (profileCodes.includes(code)) {
      return { message, hint: '请重新选择或手填可用的 Profile（ID 与版本）后再提交。' }
    }
    return { message, hint: '请对照上方字段检查填写内容后重试。' }
  }
  if (status === 409) {
    return { message, hint: '任务状态可能已变化，请返回任务列表刷新后重试。' }
  }
  if (status === 401) {
    return { message, hint: '登录状态已失效，系统会引导你重新登录。' }
  }
  return { message, hint: '' }
}

async function submit(): Promise<void> {
  if (submitting.value) return
  attempted.value = true
  submitError.value = ''
  submitErrorHint.value = ''
  if (hasErrors.value) return

  const limitPayload = buildLimitPayload(limits.value)
  if (!limitPayload) return
  const profileItems = profileChoice.value.mode === 'select' && profilesLoaded.value ? profiles.value : null
  const profilePayload = buildProfilePayload(profileChoice.value, profileItems)

  const titleTrim = form.title.trim()
  const payload: RunTaskRequest = {
    goal: form.goal.trim(),
    startUrl: form.startUrl.trim(),
    ...(titleTrim ? { title: titleTrim } : {}),
    ...(activeCase.value ? { caseId: activeCase.value.caseId } : {}),
    ...(profilePayload ? { profileId: profilePayload.profileId, profileVersion: profilePayload.profileVersion } : {}),
    ...withLimits(limitPayload),
    source: 'MANUAL',
  }

  submitting.value = true
  try {
    const res = await createRun(payload)
    if (!res || !res.taskId) {
      submitError.value = '提交成功但服务端未返回 taskId，请到任务列表查看'
      return
    }
    await router.replace({ name: 'task-detail', params: { id: res.taskId } })
  } catch (err) {
    const info = errorSummary(err)
    submitError.value = info.message
    submitErrorHint.value = info.hint
    const apiErr = asApiError(err)
    if (apiErr?.status === 404) {
      submitErrorHint.value = '请确认所选案例或 Profile 仍然存在，或返回任务列表刷新后重试。'
    }
  } finally {
    submitting.value = false
  }
}

function goBack(): void {
  void router.push({ name: 'tasks' })
}

watch(
  () => profileChoice.value.mode,
  (mode) => {
    if (mode === 'select' && !profilesLoaded.value && !profilesLoading.value && !profilesError.value) {
      void loadProfiles()
    }
  },
)

watch(
  form,
  () => {
    if (submitError.value) {
      submitError.value = ''
      submitErrorHint.value = ''
    }
  },
  { deep: true },
)

watch(
  profileChoice,
  () => {
    if (submitError.value) {
      submitError.value = ''
      submitErrorHint.value = ''
    }
  },
  { deep: true },
)

watch(
  () => route.fullPath,
  () => {
    if (submitting.value) return
    // 自由创建无需请求案例。切换路由时取消在途请求，避免迟到的模板覆盖输入。
    if (!queryString(route.query.caseId).trim()) {
      casesSeq += 1
      casesController?.abort()
      casesLoading.value = false
      casesError.value = ''
      applyQueryToForm()
    } else if (casesLoaded.value && !casesError.value) {
      applyQueryToForm()
    } else {
      void loadCases(true)
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  casesSeq += 1
  profilesSeq += 1
  casesController?.abort()
  casesController = null
})
</script>

<style scoped>
.task-create-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
  max-width: 920px;
}
.page-nav {
  line-height: 1;
}
.back-link {
  font-size: 13px;
  color: #606266;
  text-decoration: none;
}
.back-link:hover {
  color: #409eff;
}
.page-head .page-title {
  margin: 0 0 6px;
  font-size: 20px;
  font-weight: 700;
  color: #1f2d3d;
}
.page-desc {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: #909399;
}
.case-banner {
  padding: 14px 16px;
  background: #f5faff;
  border: 1px solid #d9ecff;
  border-radius: 10px;
}
.case-banner--loading {
  font-size: 13px;
  color: #909399;
  background: #fafafa;
  border-color: #ebeef5;
}
.case-banner-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.case-banner-title {
  font-size: 14px;
  font-weight: 600;
  color: #303133;
}
.case-banner-desc {
  margin: 8px 0 0;
  font-size: 13px;
  line-height: 1.65;
  color: #606266;
}
.case-banner-meta {
  margin: 8px 0 0;
  font-size: 12px;
  line-height: 1.7;
  color: #909399;
  word-break: break-word;
}
.case-banner-alert {
  margin: 0;
}
.alert-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 6px;
}
.alert-tip {
  font-size: 12px;
  color: #909399;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  color: #606266;
  word-break: break-all;
}
.form-card {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 18px 20px 20px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 10px;
}
.card-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
  padding-bottom: 10px;
  border-bottom: 1px solid #f0f2f5;
}
.card-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.card-sub {
  font-size: 12px;
  color: #909399;
}
.form-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.form-label {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
}
.optional {
  font-weight: 400;
  color: #909399;
}
.required {
  margin-left: 2px;
  color: #f56c6c;
}
.field-hint {
  font-size: 12px;
  line-height: 1.6;
  color: #909399;
}
.field-error {
  font-size: 12px;
  line-height: 1.6;
  color: #f56c6c;
}
.template-hint {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 6px 10px;
  font-size: 12px;
  line-height: 1.6;
  color: #e6a23c;
  background: #fdf6ec;
  border-radius: 6px;
}
.submit-bar {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 16px 18px;
  background: #fafbfc;
  border: 1px solid #eef0f3;
  border-radius: 10px;
}
.submit-alert {
  margin: 0;
}
.submit-alert-hint {
  font-size: 12px;
  line-height: 1.6;
  margin-top: 2px;
}
.submit-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.submit-tip {
  font-size: 12px;
  line-height: 1.6;
  color: #909399;
  flex: 1 1 260px;
}
.submit-buttons {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-left: auto;
}
@media (max-width: 720px) {
  .form-card {
    padding: 14px 14px 16px;
  }
}
</style>
