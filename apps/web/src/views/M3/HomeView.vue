<template>
  <div class="m3-page home-page">
    <!-- 目标输入 -->
    <section class="hero-panel">
      <div class="hero-heading">
        <h1 class="hero-title">想让浏览器帮你做什么？</h1>
        <p class="hero-desc">
          用一句话描述目标，Agent 会打开云浏览器替你点击、输入和提取信息；遇到需要人工判断的节点会停下来请你确认。
        </p>
      </div>
      <GoalInput
        v-model="goal"
        placeholder="例如：打开示例电商站点，搜索「机械键盘」，把前 3 个商品的名称和价格整理给我"
        :rows="4"
        :maxlength="2000"
        :disabled="submitting"
        @submit="goCreateWithGoal"
      >
        <template #actions>
          <el-button type="primary" :disabled="!canCreateWithGoal" :loading="submitting" @click="goCreateWithGoal">
            用这个目标创建任务
          </el-button>
        </template>
      </GoalInput>
      <div v-if="goalTouched && !goal.trim()" class="field-error">请先输入任务目标，或从下方选择一个案例。</div>
    </section>

    <!-- 案例库 -->
    <section class="cases-section">
      <div class="section-head">
        <div class="section-title-wrap">
          <h2 class="section-title">案例库</h2>
          <span class="section-sub">选一个预设案例，参数和开始地址会自动带到创建页</span>
        </div>
        <el-button size="small" :loading="loading" @click="reload">刷新案例</el-button>
      </div>

      <!-- 加载中骨架 -->
      <div v-if="loading && caseItems.length === 0" class="case-grid">
        <div v-for="n in 6" :key="n" class="case-skeleton">
          <el-skeleton :rows="3" animated />
        </div>
      </div>

      <!-- 加载失败 -->
      <el-alert
        v-else-if="loadError"
        type="error"
        :closable="false"
        show-icon
        :title="`案例列表加载失败：${loadError}`"
        class="cases-alert"
      >
        <template #default>
          <div class="alert-actions">
            <el-button size="small" @click="reload">重试</el-button>
            <el-button size="small" text type="primary" @click="goCreatePlain">不选案例，直接自由创建</el-button>
          </div>
        </template>
      </el-alert>

      <!-- 空态 -->
      <div v-else-if="caseItems.length === 0" class="empty-panel">
        <div class="empty-title">案例库还没有可用案例</div>
        <div class="empty-desc">当前项目尚未初始化案例，或者所有案例都被停用了。你仍然可以直接描述目标创建任务。</div>
        <el-button type="primary" plain @click="goCreatePlain">自由创建任务</el-button>
      </div>

      <!-- 案例网格 -->
      <template v-else>
        <div class="case-grid">
          <CaseCard
            v-for="c in caseItems"
            :key="c.caseId"
            :case-item="c"
            :disabled="submitting"
            @select="goCreateWithCase"
          />
        </div>
        <div v-if="loadError" class="inline-error">
          刷新失败：{{ loadError }}
          <el-button size="small" text type="primary" @click="reload">重试</el-button>
        </div>
      </template>
    </section>

    <!-- 流程说明 -->
    <section class="steps-panel">
      <div class="step-item">
        <div class="step-num">1</div>
        <div class="step-body">
          <div class="step-title">选案例或写目标</div>
          <div class="step-desc" v-text="'案例里的 {{参数}} 会替换成你填写的值，生成完整任务目标。'"></div>
        </div>
      </div>
      <div class="step-item">
        <div class="step-num">2</div>
        <div class="step-body">
          <div class="step-title">确认运行限制与登录态</div>
          <div class="step-desc">可调整步数、时长与 Token 预算；需要登录的站点先选好已验证的 Profile。</div>
        </div>
      </div>
      <div class="step-item">
        <div class="step-num">3</div>
        <div class="step-body">
          <div class="step-title">实时观看，必要时接管</div>
          <div class="step-desc">任务详情页实时展示浏览器画面与步骤时间线，可停止、接管、归还控制权或处理人工确认。</div>
        </div>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { CaseItem } from '@contracts/types'
import { listCases } from '@/api/m3/cases'
import { isAbortError } from '@/api/m3/http'
import GoalInput from './components/GoalInput.vue'
import CaseCard from './components/CaseCard.vue'
import { apiErrorMessage } from './errorMessages'

const router = useRouter()

const goal = ref('')
const goalTouched = ref(false)
const submitting = ref(false)

const caseItems = ref<CaseItem[]>([])
const loading = ref(false)
const loadError = ref('')
let controller: AbortController | null = null
let loadSeq = 0

const canCreateWithGoal = computed(() => goal.value.trim().length > 0 && goal.value.trim().length <= 2000)

function toQueryValue(value: string): string {
  return value.length > 1500 ? value.slice(0, 1500) : value
}

async function reload(): Promise<void> {
  const mySeq = ++loadSeq
  controller?.abort()
  const abort = new AbortController()
  controller = abort
  loading.value = true
  loadError.value = ''
  try {
    const res = await listCases(abort.signal)
    if (mySeq !== loadSeq) return
    const items = Array.isArray(res?.items) ? res.items : []
    caseItems.value = items.filter((c): c is CaseItem => Boolean(c && c.caseId && c.title))
  } catch (err) {
    if (isAbortError(err) || mySeq !== loadSeq) return
    loadError.value = apiErrorMessage(err, '案例加载失败，请稍后重试')
  } finally {
    if (mySeq === loadSeq) loading.value = false
  }
}

function goCreateWithGoal(): void {
  goalTouched.value = true
  if (!canCreateWithGoal.value) return
  const trimmed = goal.value.trim()
  void router.push({ name: 'task-create', query: { goal: toQueryValue(trimmed) } })
}

function goCreatePlain(): void {
  void router.push({ name: 'task-create' })
}

function goCreateWithCase(caseItem: CaseItem): void {
  const query: Record<string, string> = { caseId: caseItem.caseId }
  // 同时把已填写的目标带上：若用户先写了目标又点了案例，创建页会按 caseId 模板重新生成（以案例为准）
  void router.push({ name: 'task-create', query })
}

onMounted(() => {
  void reload()
})
</script>

<style scoped>
.home-page {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.hero-panel {
  padding: 24px 24px 20px;
  background: #f7f9fc;
  border: 1px solid #e4e9f2;
  border-radius: 12px;
}
.hero-heading {
  margin-bottom: 14px;
}
.hero-title {
  margin: 0 0 6px;
  font-size: 22px;
  font-weight: 700;
  line-height: 1.4;
  color: #1f2d3d;
}
.hero-desc {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: #606266;
  max-width: 760px;
}
.goal-count {
  font-size: 12px;
  color: #909399;
}
.field-error {
  margin-top: 8px;
  font-size: 12px;
  color: #f56c6c;
}
.cases-section {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.section-title-wrap {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}
.section-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: #303133;
}
.section-sub {
  font-size: 12px;
  color: #909399;
}
.case-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 14px;
}
.case-skeleton {
  padding: 18px 16px;
  border: 1px solid #ebeef5;
  border-radius: 10px;
  background: #fff;
}
.cases-alert {
  margin: 0;
}
.alert-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 8px;
}
.empty-panel {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 36px 20px;
  text-align: center;
  background: #fafafa;
  border: 1px dashed #dcdfe6;
  border-radius: 10px;
}
.empty-title {
  font-size: 14px;
  font-weight: 600;
  color: #303133;
}
.empty-desc {
  max-width: 480px;
  font-size: 13px;
  line-height: 1.7;
  color: #909399;
  margin-bottom: 6px;
}
.inline-error {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: #f56c6c;
}
.steps-panel {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 12px;
}
.step-item {
  display: flex;
  gap: 12px;
  padding: 14px 16px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 10px;
}
.step-num {
  flex-shrink: 0;
  width: 26px;
  height: 26px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 600;
  color: #409eff;
  background: #ecf5ff;
  border-radius: 50%;
}
.step-body {
  min-width: 0;
}
.step-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  margin-bottom: 4px;
}
.step-desc {
  font-size: 12px;
  line-height: 1.65;
  color: #909399;
}
@media (max-width: 720px) {
  .hero-panel {
    padding: 18px 16px 16px;
  }
  .hero-title {
    font-size: 19px;
  }
}
</style>
