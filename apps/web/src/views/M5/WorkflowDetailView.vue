<template>
  <div v-loading="loading">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>{{ detail?.name || '工作流' }}</span>
          <div>
            <el-button @click="router.push(`/workflows/${id}/edit`)">编辑模板</el-button>
            <el-button @click="router.push('/workflows')">返回列表</el-button>
          </div>
        </div>
      </template>

      <template v-if="detail">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="描述" :span="2">{{ detail.description || '—' }}</el-descriptions-item>
          <el-descriptions-item label="goal 模板" :span="2">
            <pre class="tpl">{{ detail.goalTemplate }}</pre>
          </el-descriptions-item>
          <el-descriptions-item label="startUrl 模板" :span="2">
            <pre class="tpl">{{ detail.startUrlTemplate }}</pre>
          </el-descriptions-item>
          <el-descriptions-item label="Profile">
            {{ detail.profileId ? `${detail.profileId} @ v${detail.profileVersion}` : '未绑定' }}
          </el-descriptions-item>
          <el-descriptions-item label="默认上限">
            {{ detail.maxSteps }} 步 / {{ detail.deadlineSeconds }} 秒 / {{ detail.budgetTokens }} tokens
          </el-descriptions-item>
        </el-descriptions>

        <el-divider content-position="left">运行参数</el-divider>

        <el-form label-width="120px" class="run-form">
          <el-form-item v-for="p in params" :key="p.name" :label="p.name" :required="Boolean(p.required)">
            <el-input v-model="values[p.name]" :placeholder="p.default ? `默认：${p.default}` : '未填且无默认值会直接 400'" />
          </el-form-item>
          <el-form-item v-if="params.length === 0">
            <span class="hint">该模板没有参数，直接运行即可。</span>
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="running" @click="run">运行</el-button>
            <span v-if="lastRun" class="hint">
              已提交：taskId {{ lastRun.taskId }} / runId {{ lastRun.runId }}。
              <el-button link type="primary" @click="router.push(`/tasks/${lastRun.taskId}`)">
                去 M3 任务详情看执行过程
              </el-button>
            </span>
          </el-form-item>
        </el-form>
      </template>
    </el-card>

    <el-card shadow="never" class="history">
      <template #header>
        <div class="card-header">
          <span>运行历史</span>
          <el-button link type="primary" @click="loadRuns">刷新</el-button>
        </div>
      </template>

      <el-table v-loading="runsLoading" :data="runs">
        <el-table-column label="发起时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column prop="renderedGoal" label="渲染后 goal" min-width="260" show-overflow-tooltip />
        <el-table-column prop="runId" label="runId" width="300" show-overflow-tooltip />
        <el-table-column label="状态 / 执行过程" width="160">
          <template #default="{ row }">
            <!-- M5 不复制 run 状态（真源在 M3），这里只给跳转入口 -->
            <el-button link type="primary" @click="router.push(`/tasks/${row.taskId}`)">
              去 M3 查看
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-empty v-if="!runsLoading && runs.length === 0" description="还没有运行过" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { RunWorkflowResponse, Workflow, WorkflowRun } from '@contracts/types'
import { getWorkflow, listWorkflowRuns, runWorkflow } from '@/api/workflows'
import { ApiError } from '@/api/client'
import { formatTime } from './format'

const route = useRoute()
const router = useRouter()
const id = computed(() => route.params.id as string)

const loading = ref(false)
const running = ref(false)
const runsLoading = ref(false)
const detail = ref<Workflow | null>(null)
const runs = ref<WorkflowRun[]>([])
const values = ref<Record<string, string>>({})
const lastRun = ref<RunWorkflowResponse | null>(null)

const params = computed(() => detail.value?.inputParams ?? [])

async function loadDetail() {
  loading.value = true
  try {
    detail.value = await getWorkflow(id.value)
    values.value = {}
    for (const p of detail.value.inputParams ?? []) {
      values.value[p.name] = p.default ?? ''
    }
  } catch (err) {
    ElMessage.error(err instanceof ApiError ? err.message : '加载模板失败')
  } finally {
    loading.value = false
  }
}

async function loadRuns() {
  runsLoading.value = true
  try {
    const result = await listWorkflowRuns(id.value)
    runs.value = result.items
  } catch (err) {
    ElMessage.error(err instanceof ApiError ? err.message : '加载运行历史失败')
  } finally {
    runsLoading.value = false
  }
}

async function run() {
  running.value = true
  try {
    lastRun.value = await runWorkflow(id.value, { params: values.value })
    ElMessage.success('运行已提交（202）')
    await loadRuns()
  } catch (err) {
    if (err instanceof ApiError && err.code === 'profile-version-invalid') {
      // 契约规定这个码的客户端动作是「重新选 Profile」，不是改参数重提
      ElMessage.error('模板绑定的 Profile 版本已失效，请编辑模板重新选择 Profile')
    } else {
      ElMessage.error(err instanceof ApiError ? err.message : '运行失败')
    }
  } finally {
    running.value = false
  }
}

onMounted(async () => {
  await loadDetail()
  await loadRuns()
})
</script>

<style scoped>
.card-header { display: flex; justify-content: space-between; align-items: center; }
.tpl { margin: 0; white-space: pre-wrap; font-family: inherit; }
.hint { color: #909399; font-size: 12px; margin-left: 8px; }
.run-form { max-width: 760px; }
.history { margin-top: 16px; }
</style>
