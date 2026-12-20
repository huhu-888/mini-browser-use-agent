<template>
  <el-card shadow="never" v-loading="loading">
    <template #header>
      <span>{{ isEdit ? '编辑工作流模板' : '新建工作流模板' }}</span>
    </template>

    <el-form :model="form" label-width="120px">
      <el-form-item label="名称" required>
        <el-input v-model="form.name" maxlength="128" show-word-limit placeholder="例如：招聘站投递简历" />
      </el-form-item>

      <el-form-item label="描述">
        <el-input v-model="form.description" type="textarea" :rows="2" maxlength="512" show-word-limit />
      </el-form-item>

      <el-form-item label="goal 模板" required>
        <el-input
          v-model="form.goalTemplate"
          type="textarea"
          :rows="3"
          placeholder="在 {site} 搜索 {keyword}，把前 3 条结果记下来"
        />
        <div class="hint">用 <code>{参数名}</code> 做占位符，运行前在服务端替换成实际值。</div>
      </el-form-item>

      <el-form-item label="startUrl 模板" required>
        <el-input v-model="form.startUrlTemplate" placeholder="https://example.com/search?q={keyword}" />
      </el-form-item>

      <el-form-item label="参数定义">
        <div class="params">
          <div v-for="(p, i) in form.inputParams" :key="i" class="param-row">
            <el-input v-model="p.name" placeholder="参数名" style="width: 160px" />
            <el-select v-model="p.type" style="width: 120px">
              <el-option label="string" value="string" />
              <el-option label="number" value="number" />
              <el-option label="boolean" value="boolean" />
            </el-select>
            <el-input v-model="p.default" placeholder="默认值（可空）" style="width: 180px" />
            <el-checkbox v-model="p.required">必填</el-checkbox>
            <el-button link type="danger" @click="form.inputParams.splice(i, 1)">删除</el-button>
          </div>
          <el-button link type="primary" @click="addParam">+ 添加参数</el-button>
        </div>
      </el-form-item>

      <el-form-item label="Profile">
        <el-select
          v-model="profileKey"
          :loading="profilesLoading"
          clearable
          filterable
          placeholder="不绑定 Profile（需要登录态的任务才选）"
          style="width: 460px"
        >
          <el-option v-for="opt in profileOptions" :key="opt.key" :label="opt.label" :value="opt.key" />
        </el-select>
        <div class="hint">
          选项来自 M6 的 Profile 列表；保存的是 profileId + 该 Profile 当前的版本号（成对存，M3 对这两个字段做成对强校验）。
          Profile 更新后旧版本会失效，运行时报 profile-version-invalid 时回来重选一次即可。
        </div>
      </el-form-item>

      <el-form-item label="输出格式">
        <el-input v-model="form.outputFormat" placeholder="例如：返回 JSON 数组，字段 title/url" />
      </el-form-item>

      <el-form-item label="默认上限">
        <div class="limits">
          <span>步骤</span>
          <el-input-number v-model="form.maxSteps" :min="1" :max="60" />
          <span>时长(秒)</span>
          <el-input-number v-model="form.deadlineSeconds" :min="60" :max="3600" />
          <span>token 预算</span>
          <el-input-number v-model="form.budgetTokens" :min="10000" :max="2000000" :step="10000" />
        </div>
      </el-form-item>

      <el-form-item>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
        <el-button @click="router.back()">取消</el-button>
      </el-form-item>
    </el-form>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { ProfileMeta, WorkflowInputParam, WorkflowUpsertRequest } from '@contracts/types'
import { createWorkflow, getWorkflow, listProfiles, updateWorkflow } from '@/api/workflows'
import { ApiError } from '@/api/client'

const route = useRoute()
const router = useRouter()

const id = computed(() => (route.params.id as string | undefined) ?? '')
const isEdit = computed(() => id.value !== '')
const loading = ref(false)
const saving = ref(false)

const form = ref<WorkflowUpsertRequest & { inputParams: WorkflowInputParam[] }>({
  name: '',
  description: '',
  goalTemplate: '',
  startUrlTemplate: '',
  inputParams: [],
  profileId: undefined,
  profileVersion: undefined,
  outputFormat: '',
  maxSteps: 30,
  deadlineSeconds: 600,
  budgetTokens: 200000,
})

function addParam() {
  form.value.inputParams.push({ name: '', type: 'string', default: undefined, required: false })
}

// ---- Profile 下拉：值取 id + 当前版本，成对写进表单 ----

const profiles = ref<ProfileMeta[]>([])
const profilesLoading = ref(false)

function optionKey(p: ProfileMeta) {
  return `${p.profileId}@${p.currentVersion}`
}

const profileKey = computed({
  get: () =>
    form.value.profileId && form.value.profileVersion
      ? `${form.value.profileId}@${form.value.profileVersion}`
      : '',
  set: (key: string) => {
    if (!key) {
      form.value.profileId = undefined
      form.value.profileVersion = undefined
      return
    }
    const hit = profiles.value.find(p => optionKey(p) === key)
    if (hit) {
      form.value.profileId = hit.profileId
      form.value.profileVersion = hit.currentVersion
    }
  },
})

const profileOptions = computed(() => {
  const options = profiles.value.map(p => ({
    key: optionKey(p),
    label: `${p.name}（${p.profileId} · v${p.currentVersion}）`,
  }))
  // 编辑旧模板时，库里存的版本可能已被新版本取代：列表里没有这一项，
  // 补一个提示项，让用户看见「当前存的是哪个版本」并知道需要重选。
  const currentKey = profileKey.value
  if (currentKey && !options.some(o => o.key === currentKey)) {
    options.unshift({
      key: currentKey,
      label: `已失效：${form.value.profileId} · v${form.value.profileVersion}（请重新选择）`,
    })
  }
  return options
})

async function loadProfiles() {
  profilesLoading.value = true
  try {
    profiles.value = (await listProfiles()).items ?? []
  } catch (err) {
    ElMessage.warning(
      err instanceof ApiError ? `Profile 列表加载失败：${err.message}` : 'Profile 列表加载失败，本次可先不绑定',
    )
  } finally {
    profilesLoading.value = false
  }
}

async function load() {
  if (!isEdit.value) {
    return
  }
  loading.value = true
  try {
    const w = await getWorkflow(id.value)
    form.value = {
      name: w.name,
      description: w.description ?? '',
      goalTemplate: w.goalTemplate,
      startUrlTemplate: w.startUrlTemplate,
      inputParams: (w.inputParams ?? []).map(p => ({ ...p })),
      profileId: w.profileId ?? undefined,
      profileVersion: w.profileVersion ?? undefined,
      outputFormat: w.outputFormat ?? '',
      maxSteps: w.maxSteps,
      deadlineSeconds: w.deadlineSeconds,
      budgetTokens: w.budgetTokens,
    }
  } catch (err) {
    ElMessage.error(err instanceof ApiError ? err.message : '加载模板失败')
  } finally {
    loading.value = false
  }
}

async function save() {
  saving.value = true
  try {
    const body: WorkflowUpsertRequest = {
      ...form.value,
      // 空串统一转 null，交给服务端按「可选字段」处理
      description: form.value.description || undefined,
      outputFormat: form.value.outputFormat || undefined,
      profileId: form.value.profileId || undefined,
      profileVersion: form.value.profileVersion || undefined,
      inputParams: form.value.inputParams.map(p => ({
        name: p.name,
        type: p.type ?? 'string',
        default: p.default || undefined,
        required: Boolean(p.required),
      })),
    }
    const saved = isEdit.value
      ? await updateWorkflow(id.value, body)
      : await createWorkflow(body)
    ElMessage.success('已保存')
    router.push(`/workflows/${saved.id}`)
  } catch (err) {
    ElMessage.error(err instanceof ApiError ? err.message : '保存失败')
  } finally {
    saving.value = false
  }
}

onMounted(() => {
  loadProfiles()
  load()
})
</script>

<style scoped>
.hint { color: #909399; font-size: 12px; margin-top: 4px; }
.params { width: 100%; }
.param-row { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; }
.limits { display: flex; gap: 8px; align-items: center; }
code { background: #f4f4f5; padding: 1px 4px; border-radius: 3px; }
</style>
