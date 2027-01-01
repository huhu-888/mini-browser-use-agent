<template>
  <div class="task-create-page">
    <div class="create-scroll">
      <header class="console-heading create-heading">
        <div class="heading-left">
          <el-button class="back-btn" :icon="ArrowLeft" text aria-label="返回任务列表" @click="goBack" />
          <div class="heading-title"><h1>新建任务</h1><p class="heading-sub">填写任务内容与运行设置，提交后立即开始运行。</p></div>
        </div>
        <el-button class="cases-entry" :disabled="submitting" :icon="Notebook" @click="openCases"> 从案例填入 </el-button>
      </header>
      <el-dialog class="form-dialog" v-model="casePicker" title="案例库" width="min(520px, 92vw)">
        <el-skeleton v-if="casesLoading" :rows="3" animated />
        <el-alert v-else-if="casesError" :title="casesError" type="warning" :closable="false" />
        <p v-else-if="!cases.length" class="case-picker-empty">暂无可用案例，可关闭此窗口后自由填写。</p>
        <div v-else class="case-picker-list"><CaseCard v-for="c in cases" :key="c.caseId" :case-item="c" @select="chooseCase" /></div>
      </el-dialog>
      <div v-if="casesLoading && !casePicker" class="case-banner case-banner--loading">正在加载案例信息…</div>
      <el-alert v-else-if="casesError && !casePicker" type="error" :closable="false" show-icon
        :title="`案例信息加载失败：${casesError}`" class="case-banner-alert">
        <template #default>
          <div class="alert-actions">
            <el-button size="small" @click="loadCases(Boolean(queryCaseId))">重试</el-button>
            <span class="alert-tip">也可以不依赖案例，直接填写目标与起始网址。</span>
          </div></template>
      </el-alert>
      <el-alert v-else-if="caseNotFound" type="warning" :closable="false" show-icon
        :title="`未找到案例「${queryCaseId}」（可能已停用或被删除），已按自由创建处理`" class="case-banner-alert" />
      <div class="edit-layout">
        <section class="surface form-card">
          <div class="form-section-head">
            <h2><StudioIcon name="pen" /> 任务内容 </h2>
            <span v-if="activeCase" class="case-name" :title="activeCase.title">
              <StudioIcon name="book" />
              <span class="case-name-text">{{ activeCase.title }}</span>
            </span>
          </div>
          <div class="form-group">
            <div class="form-item">
              <label class="form-label" for="m3-create-title"> 任务名称 <span class="optional">（可选）</span></label>
              <el-input id="m3-create-title" v-model="form.title" placeholder="留空时取目标前 40 字" maxlength="100"
                show-word-limit clearable :disabled="submitting" />
              <div v-if="titleError" class="field-error">{{ titleError }}</div>
            </div>
            <div class="form-item">
              <label class="form-label" for="m3-create-url"> 起始网址 <span class="required">*</span></label>
              <el-input id="m3-create-url" v-model="form.startUrl" :title="form.startUrl || '起始网址'"
                :prefix-icon="Link" placeholder="https://example.com" clearable :disabled="submitting"
                @keyup.enter="submit" />
              <div v-if="startUrlError" class="field-error" role="alert">{{ startUrlError }}</div>
              <div v-if="showFullStartUrl" class="url-full">
                <span class="url-full-value">{{ form.startUrl.trim() }}</span>
                <el-button size="small" text type="primary" :disabled="submitting" @click="copyStartUrl"> 复制完整网址 </el-button>
              </div>
            </div>
          </div>
          <div class="form-group">
            <div v-if="activeCase && activeCase.params && activeCase.params.length > 0" class="form-item">
              <CaseParamForm :model-value="paramValues" :params="activeCase.params" :disabled="submitting"
                @update:model-value="onParamValuesChange" />
              <div v-if="paramError" class="field-error">{{ paramError }}</div>
              <div v-if="templateDirtyHint" class="template-hint">
                <span>当前目标文案与按参数默认生成的结果不同，未自动覆盖。</span>
                <el-button size="small" text type="primary" :disabled="submitting" @click="regenerateGoal"> 用当前参数重新生成目标 </el-button>
              </div>
            </div>
            <div class="form-item">
              <label class="form-label" for="m3-create-goal"> 任务目标 <span class="required">*</span></label>
              <div id="m3-create-goal">
                <GoalInput v-model="form.goal" placeholder="说明希望浏览器完成的操作和返回的结果" :rows="4"
                  :maxlength="GOAL_MAX_LENGTH" :disabled="submitting" @submit="submit" />
              </div>
              <div v-if="goalError" class="field-error">{{ goalError }}</div>
            </div>
          </div>
        </section>
        <aside class="surface settings-card">
          <div class="form-section-head"><h2><StudioIcon name="tune" /> 运行设置 </h2></div>
          <div class="form-item settings-group">
            <div class="form-label">登录档案</div>
            <el-alert v-if="profileNotice" type="warning" :closable="false" show-icon :title="profileNotice"
              class="profile-prefill-alert" />
            <ProfileSelector v-model="profileChoice" :profiles="profiles" :loading="profilesLoading"
              :load-error="profilesError" :disabled="submitting" :external-errors="profileErrors"
              @refresh="loadProfiles" />
          </div>
          <LimitForm v-model="limits" :disabled="submitting" :external-errors="limitErrors" />
        </aside>
      </div>
    </div>
    <section class="submit-bar">
      <div v-if="submitError || (attempted && hasErrors)" class="submit-status">
        <el-alert v-if="submitError" type="error" :closable="false" show-icon :title="submitError" class="submit-alert">
          <template v-if="submitErrorHint" #default><div class="submit-alert-hint">{{ submitErrorHint }}</div></template>
        </el-alert>
        <el-alert v-else-if="attempted && hasErrors" type="warning" :closable="false" show-icon
          title="请先修正表单中标红的问题，再提交任务" class="submit-alert" />
      </div>
      <div class="submit-actions">
        <div class="submit-buttons">
          <el-button :disabled="submitting" @click="goBack">取消</el-button>
          <el-button type="primary" :icon="VideoPlay" :loading="submitting" :disabled="submitting" @click="submit">
            {{ submitting ? '提交中…' : '提交任务' }}
          </el-button>
        </div>
      </div>
    </section>
  </div>
</template>
<script setup lang="ts">
import { ElMessage, ElMessageBox } from 'element-plus'
import StudioIcon from '@/components/StudioIcon.vue'
import { ArrowLeft, Link, Notebook, VideoPlay } from '@element-plus/icons-vue'
import CaseCard from './components/CaseCard.vue'
import { nextTick, computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CaseItem, ProfileMeta, RunTaskRequest } from '@contracts/types'
import { asApiError, isAbortError } from '@/api/m3/http'
import { listCases } from '@/api/m3/cases'
import { createRun } from '@/api/m3/runs'
import { listProfiles } from '@/api/m3/profiles'
import { useProject } from '@/composables/m3/useProject'
import GoalInput from './components/GoalInput.vue'
import CaseParamForm from './components/CaseParamForm.vue'
import LimitForm from './components/LimitForm.vue'
import ProfileSelector from './components/ProfileSelector.vue'
import { buildLimitPayload, defaultLimitForm, validateLimitForm, withLimits, type LimitFormErrors, type LimitFormValue } from './limitForm'
import { buildProfilePayload, emptyProfileChoice, resolveProfilePrefill, validateProfileSelection, type ProfileChoice,
  type ProfileErrors } from './profileSelection'
import { renderGoalTemplate } from './presentation'
import { apiErrorMessage } from './errorMessages'
import { GOAL_MAX_LENGTH, goalFromTaskCreateHash } from './createFlow'
interface ParsedQuery { caseId: string; goal: string; startUrl: string; title: string; profileId: string;
  profileVersion: string; flatParams: Record<string, string>; jsonParams: Record<string, string> }
interface FormErrors { title: string; goal: string; startUrl: string }
const route = useRoute(), router = useRouter()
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
  const reserved = ['caseId', 'goal', 'params', 'startUrl', 'title', 'profileId', 'profileVersion']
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
      // params 不是合法 JSON 时忽略，参数仍可手工填写
    }
  }
  return {
    caseId: queryString(q.caseId).trim(), goal: queryString(q.goal) || goalFromTaskCreateHash(route.hash),
    startUrl: queryString(q.startUrl).trim(), title: queryString(q.title), profileId: queryString(q.profileId).trim(),
    profileVersion: queryString(q.profileVersion).trim(), flatParams, jsonParams }
}
const submitting = ref(false), attempted = ref(false), submitError = ref(''), submitErrorHint = ref('')
const cases = ref<CaseItem[]>([]), casesLoaded = ref(false), casesLoading = ref(false), casesError = ref('')
const queryCaseId = ref(''), activeCase = ref<CaseItem | null>(null)
const caseNotFound = computed(() => casesLoaded.value && queryCaseId.value !== '' && activeCase.value === null)
let casesController: AbortController | null = null, casesSeq = 0
const form = reactive({ title: '', goal: '', startUrl: '' })
const paramValues = ref<Record<string, string>>({}), limits = ref<LimitFormValue>(defaultLimitForm())
const profileChoice = ref<ProfileChoice>(emptyProfileChoice()), profileNotice = ref('')
let lastAutoGoal = ''
const templateDirtyHint = ref(false)
let prefillPending = false, lastAppliedProfileKey = ''
const profiles = ref<ProfileMeta[]>([]), profilesLoaded = ref(false), profilesLoading = ref(false)
const profilesError = ref('')
let profilesSeq = 0
function resetTemplateState(): void { lastAutoGoal = ''; templateDirtyHint.value = false }
function profileChoiceKey(choice: ProfileChoice): string {
  if (choice.mode === 'none') return 'none'
  return `${choice.mode}|${choice.profileId}|${choice.profileVersion ?? ''}`
}
// 程序内更新 profileChoice 时同步记录 key，避免被 watcher 误判为「用户手动改选」。
function setProfileChoice(choice: ProfileChoice): void {
  lastAppliedProfileKey = profileChoiceKey(choice)
  profileChoice.value = choice
}
function applyProfilePrefill(parsed: ParsedQuery): void {
  profileNotice.value = ''
  const items = profilesLoaded.value && !profilesError.value ? profiles.value : null
  const result = resolveProfilePrefill(parsed.profileId, parsed.profileVersion, items)
  prefillPending = result.pending
  setProfileChoice(result.choice)
  profileNotice.value = result.notice
  if (result.pending && !profilesLoading.value) {
    if (profilesError.value) {
      // 列表已经加载失败：无法确认原 Profile 是否可用，回退匿名并提示，避免保留一个无法提交的选中值。
      fallbackPrefillWhenProfilesUnavailable(parsed)
    } else { void loadProfiles() }
  }
}
// Profile 列表不可用（未选项目/加载失败）时回退匿名并给出可见提示，不阻断创建页其它输入。
function fallbackPrefillWhenProfilesUnavailable(parsed: ParsedQuery): void {
  prefillPending = false
  setProfileChoice(emptyProfileChoice())
  const id = parsed.profileId || '（缺少 Profile ID）'
  const version = parsed.profileVersion ? `v${parsed.profileVersion}` : '（缺少版本）'
  profileNotice.value = `Profile 列表加载失败，无法确认原任务使用的 Profile（${id} · ${version}）是否仍可用，已回退为匿名模式；可重试加载后重新选择。`
}
function reconcileProfilePrefill(): void {
  if (!prefillPending) return
  const parsed = parseQuery()
  const result = resolveProfilePrefill(parsed.profileId, parsed.profileVersion, profiles.value)
  prefillPending = result.pending
  setProfileChoice(result.choice)
  profileNotice.value = result.notice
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
  profileNotice.value = ''
  prefillPending = false
  setProfileChoice(emptyProfileChoice())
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
  applyProfilePrefill(parsed)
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
    if (prefillPending) fallbackPrefillWhenProfilesUnavailable(parseQuery())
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
    reconcileProfilePrefill()
  } catch (err) {
    if (mySeq !== profilesSeq) return
    // 迟到的旧会话响应也不能清空当前的 Profile 选择。
    if (asApiError(err)?.status === 401) return
    profilesError.value = apiErrorMessage(err, 'Profile 列表加载失败，请稍后重试')
    if (prefillPending) fallbackPrefillWhenProfilesUnavailable(parseQuery())
  } finally { if (mySeq === profilesSeq) profilesLoading.value = false }
}
function regenerateGoal() { updateGoal(true) }
function onParamValuesChange(next: Record<string, string>) {
  paramValues.value = next
  updateGoal(false)
}
// 参数联动不能覆盖用户手工编辑的目标。
function updateGoal(force: boolean) {
  if (!activeCase.value) return
  const next = renderGoalTemplate(activeCase.value.goalTemplate || '', paramValues.value)
  if (force || !form.goal.trim() || form.goal === lastAutoGoal) form.goal = lastAutoGoal = next
  templateDirtyHint.value = next !== form.goal
}
function isValidHttpUrl(raw: string): boolean {
  if (!raw) return false
  try {
    const u = new URL(raw)
    return u.protocol === 'http:' || u.protocol === 'https:'
  } catch { return false }
}
const titleError = computed(() => attempted.value && form.title.length > 100 ? '任务标题不能超过 100 个字符' : '')
const goalError = computed(() => {
  if (!attempted.value) return ''
  const g = form.goal.trim()
  if (!g) return '请填写任务目标'
  if (g.length > GOAL_MAX_LENGTH) return `任务目标不能超过 ${GOAL_MAX_LENGTH} 个字符`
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
// 长网址在单行输入框里只能横向滚动查看；给出全文与一键复制，避免移动端“盲滚”核对。
const showFullStartUrl = computed(() => form.startUrl.trim().length > 48)
async function copyStartUrl(): Promise<void> {
  const value = form.startUrl.trim()
  if (!value) return
  try {
    if (!navigator.clipboard?.writeText) throw new Error('clipboard unavailable')
    await navigator.clipboard.writeText(value)
    ElMessage.success('已复制完整网址')
  } catch { ElMessage.warning('无法自动复制，请在输入框内全选网址后手动复制') }
}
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
const hasErrors = computed(() => Boolean(titleError.value || goalError.value || startUrlError.value || paramError.value) ||
    Object.keys(limitErrors.value).length > 0 || Object.keys(profileErrors.value).length > 0)
function errorSummary(err: unknown): { message: string; hint: string } {
  const apiErr = asApiError(err), message = apiErrorMessage(err, '提交失败，请稍后重试')
  const status = apiErr?.status ?? 0, code = apiErr?.code ?? ''
  if (status === 429) return { message, hint: '服务繁忙或排队已满，请稍后重试；已填写的内容不会丢失。' }
  if (status === 403) return { message, hint: '请确认当前账号在所选项目中有创建任务的权限，或切换到有权限的项目。' }
  if (status === 400) {
    const profileCodes = ['profile-version-invalid', 'profile-not-found', 'profile-deleted', 'profile-ref-invalid']
    if (profileCodes.includes(code)) return { message, hint: '请重新选择或手填可用的 Profile（ID 与版本）后再提交。' }
    return { message, hint: '请对照上方字段检查填写内容后重试。' }
  }
  if (status === 409) return { message, hint: '任务状态可能已变化，请返回任务列表刷新后重试。' }
  if (status === 401) return { message, hint: '登录状态已失效，已清理登录信息并跳转登录页；重新登录后可返回本页重新填写并提交。' }
  return { message, hint: '' }
}
async function submit(): Promise<void> {
  if (submitting.value) return
  attempted.value = true
  submitError.value = ''
  submitErrorHint.value = ''
  if (hasErrors.value) {
    await nextTick()
    document.querySelector('.task-create-page :is(.field-error,.profile-error,.limit-error)')?.scrollIntoView({ block: 'center' })
    return
  }
  const limitPayload = buildLimitPayload(limits.value)
  if (!limitPayload) return
  const profileItems = profileChoice.value.mode === 'select' && profilesLoaded.value ? profiles.value : null
  const profilePayload = buildProfilePayload(profileChoice.value, profileItems)
  const titleTrim = form.title.trim()
  const payload: RunTaskRequest = {
    goal: form.goal.trim(), startUrl: form.startUrl.trim(),...(titleTrim ? { title: titleTrim } : {}),
    ...(activeCase.value ? { caseId: activeCase.value.caseId } : {}),
    ...(profilePayload ? { profileId: profilePayload.profileId, profileVersion: profilePayload.profileVersion } : {}),
    ...withLimits(limitPayload), source: 'MANUAL' }
  submitting.value = true
  try {
    const res = await createRun(payload)
    if (!res || !res.taskId) { submitError.value = '提交成功但服务端未返回 taskId，请到任务列表查看'; return }
    await router.replace({ name: 'task-detail', params: { id: res.taskId } })
  } catch (err) {
    const info = errorSummary(err)
    submitError.value = info.message
    submitErrorHint.value = info.hint
    const apiErr = asApiError(err)
    if (apiErr?.status === 404) submitErrorHint.value = '请确认所选案例或 Profile 仍然存在，或返回任务列表刷新后重试。'
  } finally { submitting.value = false }
}
const casePicker = ref(false)
async function openCases() {
  casePicker.value = true
  if (!casesLoaded.value || casesError.value) await loadCases(false)
}
async function chooseCase(item: CaseItem) {
  const customLimits = JSON.stringify(limits.value) !== JSON.stringify(defaultLimitForm())
  if (form.goal.trim() || form.startUrl.trim() || form.title.trim() || profileChoice.value.mode !== 'none' || customLimits) {
    try {
      await ElMessageBox.confirm('新案例会替换当前任务内容和运行设置。', '替换当前草稿？', {
        confirmButtonText: '替换', cancelButtonText: '保留草稿' })
    } catch { return }
  }
  casePicker.value = false
  const to = { name: 'task-create', query: { caseId: item.caseId } }
  if (route.fullPath === router.resolve(to).fullPath) applyQueryToForm()
  else await router.push(to)
}
function goBack(): void { void router.push({ name: 'tasks' }) }
watch(() => profileChoice.value.mode, (mode) => {
    if (mode === 'select' && !profilesLoaded.value && !profilesLoading.value && !profilesError.value) { void loadProfiles() }
  })
watch(form, () => { if (submitError.value) { submitError.value = ''; submitErrorHint.value = '' } }, { deep: true })
watch(profileChoice, () => {
    const key = profileChoiceKey(profileChoice.value)
    if (key !== lastAppliedProfileKey) {
      // 用户手动改了 Profile 选择：停止用原任务 Profile 校正，并收起回退提示。
      lastAppliedProfileKey = key
      prefillPending = false
      profileNotice.value = ''
    }
    if (submitError.value) { submitError.value = ''; submitErrorHint.value = '' }
  }, { deep: true })
watch(() => route.fullPath, () => {
    if (submitting.value) return
    // 切换路由时取消在途请求，避免迟到的模板覆盖输入。
    if (!queryString(route.query.caseId).trim()) {
      casesSeq += 1
      casesController?.abort()
      casesLoading.value = false
      casesError.value = ''
      applyQueryToForm()
    } else if (casesLoaded.value && !casesError.value) { applyQueryToForm() } else { void loadCases(true) }
  }, { immediate: true })
onBeforeUnmount(() => {
  casesSeq += 1
  profilesSeq += 1
  casesController?.abort()
  casesController = null
})
</script>


<style scoped>
.task-create-page { width: 100%; max-width: 1140px; min-width: 0; margin: 0 auto; padding: 28px var(--gutter) 22px; }
.create-heading { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px 16px; min-height: 0; margin: 0 0 24px; }
.heading-left { display: flex; align-items: center; flex: 1 1 auto; gap: 12px; min-width: 0; }
.back-btn.el-button { flex: none; width: 40px; height: 40px; min-height: 40px; margin: 0; padding: 0; border-radius: var(--radius-pill);
  background: var(--soft); color: var(--ink); box-shadow: none; }
.back-btn.el-button:hover { background: var(--hover); color: var(--ink); }
.back-btn :deep(.el-icon) { font-size: 17px; }
.heading-title { display: grid; gap: 5px; min-width: 0; }
.heading-title h1 { margin: 0; color: var(--ink); font-size: clamp(28px, 2.6vw, 36px); font-weight: 650; line-height: 1.12; letter-spacing: -0.04em; }
.heading-sub { margin: 0 !important; color: var(--muted); font-size: 13.5px; line-height: 1.5; letter-spacing: 0; }
.cases-entry.el-button { flex: none; margin: 0 0 0 auto; min-height: 40px; padding: 0 16px; border-radius: var(--radius-pill); font-size: 13.5px;
  font-weight: 550; }
.case-banner, .case-banner-alert { margin: 0 0 16px; }
.case-banner--loading { padding: 12px 14px; border-radius: 14px; background: var(--soft); color: var(--muted); font-size: 13px; line-height: 1.5; }
.case-banner-alert { border-radius: 16px; }
.alert-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 10px; margin-top: 2px; }
.alert-actions .el-button { margin: 0; min-height: 32px; border-radius: var(--radius-pill); }
.alert-tip { color: var(--muted); font-size: 12.5px; line-height: 1.5; }
.edit-layout { display: grid; grid-template-columns: minmax(0, 1fr) 356px; align-items: start; gap: 20px; padding: 0 0 18px; }
.edit-layout > * { min-width: 0; }
.form-card, .settings-card { padding: 28px; border-radius: 24px; }
.form-card { padding-bottom: 26px; }
.settings-card { padding: 24px; }
@media (min-width: 1031px) {
  .settings-card { position: sticky; top: calc(var(--nav-height, 0px) + 20px); max-height: calc(100dvh - var(--nav-height, 0px) - 40px); overflow-y: auto;
    scrollbar-width: thin; scrollbar-color: color-mix(in srgb, var(--muted) 28%, transparent) transparent; }
}
.form-section-head { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px 12px; margin: 0 0 20px; }
.form-section-head h2, .settings-card > h2 { display: flex; align-items: center; gap: 8px; margin: 0; color: var(--ink); font-size: 17px; font-weight: 600;
  line-height: 1.3; letter-spacing: -0.02em; }
.form-section-head h2 .studio-icon, .settings-card > h2 .studio-icon { flex: none; width: 18px; height: 18px; color: var(--muted); }
.case-name { display: inline-flex; align-items: center; gap: 6px; max-width: min(100%, 300px); margin: 0; padding: 5px 10px;
  border-radius: var(--radius-pill); background: var(--soft); color: var(--muted); font-size: 12.5px; font-weight: 500; line-height: 1.35; }
.case-name .studio-icon { flex: none; width: 14px; height: 14px; }
.case-name-text { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.form-group + .form-group { margin-top: 22px; padding-top: 22px; border-top: 1px solid var(--line); }
.form-item { min-width: 0; margin: 0 0 20px; }
.form-group > .form-item:last-child { margin-bottom: 0; }
.form-label { display: flex; align-items: center; gap: 4px; margin: 0 0 8px; color: var(--ink); font-size: 13px; font-weight: 550; line-height: 1.45;
  letter-spacing: -0.005em; }
.optional { color: var(--muted); font-size: 12.5px; font-weight: 400; }
.required { color: var(--el-color-danger); font-weight: 600; }
.field-error { margin-top: 6px; color: var(--el-color-danger); font-size: 12.5px; line-height: 1.5; }
.url-full { display: flex; align-items: center; flex-wrap: wrap; gap: 2px 8px; margin-top: 8px; padding: 8px 10px; border-radius: 12px;
  background: var(--soft); color: var(--muted); font-size: 12px; line-height: 1.55; }
.url-full-value { flex: 1 1 180px; min-width: 0; overflow-wrap: anywhere; word-break: break-all; user-select: all; }
.url-full .el-button { margin: 0; padding: 0 6px; font-size: 12px; }
@media (max-width: 700px) { .url-full .el-button { min-height: 44px; font-size: 13px; } }
.form-card :deep(.form-item > .el-input .el-input__wrapper) { min-height: 42px; padding-inline: 12px; border-radius: 12px; }
.form-card :deep(.form-item > .el-input .el-input__inner) { font-size: 14px; }
.template-hint { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; margin: 10px 0 0; padding: 9px 12px; border: 1px solid var(--line);
  border-radius: 12px; background: var(--alt); color: var(--muted); font-size: 12.5px; line-height: 1.55; }
.template-hint .el-button { margin: 0; min-height: 30px; padding: 0 8px; font-size: 12.5px; }
.settings-card .form-section-head { margin-bottom: 16px; }
.settings-group { margin-bottom: 0; }
.settings-group > .form-label, .settings-card > .form-label { display: flex; align-items: center; gap: 4px; margin: 0 0 8px; color: var(--ink);
  font-size: 13px; font-weight: 550; line-height: 1.45; letter-spacing: -0.005em; }
.profile-prefill-alert { margin: 0 0 10px; border-radius: 14px; }
.submit-bar { position: sticky; bottom: 12px; z-index: 5; display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap;
  gap: 10px 14px; margin: 8px 0 0; padding: 10px 12px; border: 1px solid var(--line); border-radius: 22px;
  background: color-mix(in srgb, var(--paper) 88%, transparent); -webkit-backdrop-filter: saturate(160%) blur(20px);
  backdrop-filter: saturate(160%) blur(20px); box-shadow: 0 8px 28px rgba(15, 23, 42, 0.08), 0 1px 2px rgba(15, 23, 42, 0.04); }
@supports not ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px))) { .submit-bar { background: var(--paper); } }
.submit-status { display: grid; flex: 1 1 320px; gap: 6px; min-width: 0; padding-left: 8px; }
.submit-alert { margin: 0; border-radius: 14px; }
.submit-alert :deep(.el-alert__content) { padding-block: 0; }
.submit-alert-hint { font-size: 12.5px; line-height: 1.5; }
.submit-actions { display: flex; align-items: center; justify-content: flex-end; flex: 0 0 auto; margin-left: auto; }
.submit-buttons { display: flex; align-items: center; gap: 8px; }
.submit-buttons .el-button { height: 42px; min-height: 42px; margin: 0; padding: 0 18px; border-radius: var(--radius-pill); font-size: 14px; }
.submit-buttons .el-button--primary { min-width: 124px; padding: 0 22px; font-weight: 600; letter-spacing: -0.005em; }
.submit-buttons .el-button--primary :deep(.el-icon + span) { margin-left: 6px; }
.case-picker-empty { margin: 0; color: var(--muted); font-size: 13.5px; line-height: 1.6; }
.case-picker-list { display: grid; padding: 5px; border: 1px solid var(--line); border-radius: 20px; background: var(--paper); }
.case-picker-list :deep(.case-card + .case-card)::before { content: ''; position: absolute; top: 0; left: 48px; right: 12px; height: 1px;
  background: var(--line); opacity: 0.8; pointer-events: none; }
.case-picker-list :deep(.case-card:hover)::before, .case-picker-list :deep(.case-card:hover + .case-card)::before { opacity: 0; }
.case-picker-list :deep(.case-card:first-child .case-icon) { background: var(--action-soft); color: var(--action-text); }
@media (max-width: 1030px) {
  .edit-layout { grid-template-columns: minmax(0, 1fr); gap: 16px; }
  .submit-bar { bottom: 10px; }
}
@media (max-width: 700px) {
  .task-create-page { padding: 20px var(--gutter) 16px; }
  .create-heading { align-items: center; flex-wrap: nowrap; gap: 10px; margin-bottom: 16px; }
  .heading-left { gap: 10px; }
  .back-btn.el-button { width: 44px; height: 44px; min-height: 44px; }
  .heading-title { gap: 3px; }
  .heading-title h1 { font-size: 26px; letter-spacing: -0.035em; }
  .heading-sub { font-size: 12.5px; line-height: 1.45; }
  .cases-entry.el-button { min-height: 44px; padding: 0 13px; font-size: 13px; }
  .edit-layout { gap: 14px; padding-bottom: 12px; }
  .form-card, .settings-card { padding: 20px 18px; border-radius: 22px; }
  .form-card { padding-bottom: 20px; }
  .form-section-head { margin-bottom: 16px; }
  .form-section-head h2 { font-size: 16px; }
  .form-group + .form-group { margin-top: 18px; padding-top: 18px; }
  .form-item { margin-bottom: 18px; }
  .form-label { font-size: 13.5px; }
  .form-card :deep(.form-item > .el-input .el-input__wrapper) { min-height: 44px; }
  .form-card :deep(.form-item > .el-input .el-input__inner) { font-size: 16px; }
  .submit-bar { bottom: 8px; gap: 8px; padding: 10px; border-radius: 20px; }
  .submit-status { flex: 1 1 100%; padding-left: 0; }
  .submit-actions { flex: 1 1 100%; }
  .submit-buttons { width: 100%; gap: 8px; }
  .submit-buttons .el-button { height: 44px; min-height: 44px; padding-inline: 14px; }
  .submit-buttons .el-button--primary { flex: 1; min-width: 0; padding-inline: 18px; }
  .submit-buttons .el-button:not(.el-button--primary) { flex: 0 0 auto; min-width: 68px; }
}
@media (max-width: 360px) {
  .task-create-page { padding-inline: 14px; }
  .form-card, .settings-card { padding: 18px 14px; border-radius: 20px; }
  .heading-title h1 { font-size: 24px; }
  .back-btn.el-button { width: 42px; height: 42px; min-height: 42px; }
  .cases-entry.el-button { padding-inline: 11px; }
}
@media (prefers-reduced-motion: reduce) { .submit-bar { scroll-behavior: auto; } }
.create-scroll { display: contents; }
@media (max-width: 700px) {
  .task-create-page { display: flex; flex-direction: column; height: 100%; padding-block: 0 env(safe-area-inset-bottom); }
  .create-scroll { display: block; overflow: auto; scroll-padding-block: 24px; padding: 16px 2px; }
  .submit-bar { position: static; flex: none; margin: 6px 0; border-radius: 16px; }
  .submit-status { max-height: 20dvh; overflow: auto; }
}
</style>
