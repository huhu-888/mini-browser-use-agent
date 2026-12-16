<template>
  <!-- 首次登录且没有任何项目：作为页面主体展示创建引导，创建成功后由 App.vue 切回正常路由页面 -->
  <div v-if="onboarding" class="project-onboarding">
    <h3 class="onboarding-title">还没有项目</h3>
    <p class="onboarding-desc">创建第一个项目后，即可开始使用任务、浏览器、Profile 与评测功能。项目内数据按项目隔离。</p>
    <el-alert v-if="createError" class="onboarding-alert" type="error" :title="createError" :closable="false" show-icon />
    <div class="onboarding-form">
      <el-input
        v-model="newName"
        maxlength="100"
        placeholder="请输入项目名称"
        clearable
        :disabled="creating"
        @keyup.enter="submitCreate"
      />
      <el-button type="primary" :loading="creating" @click="submitCreate">创建项目</el-button>
    </div>
  </div>

  <!-- 顶栏：当前项目切换 + 新建项目 -->
  <div v-else class="project-switcher">
    <span class="project-label">当前项目</span>
    <el-select
      :model-value="authState.projectId"
      placeholder="选择项目"
      style="width: 200px"
      :disabled="creating"
      @change="handleSelect"
    >
      <el-option v-for="item in authState.projects" :key="item.id" :label="item.name" :value="item.id" />
    </el-select>
    <el-button @click="openDialog">新建项目</el-button>

    <el-dialog v-model="createVisible" title="新建项目" width="420px" append-to-body @closed="handleClosed">
      <el-alert v-if="createError" class="switch-alert" type="error" :title="createError" :closable="false" show-icon />
      <el-form label-position="top" @submit.prevent="submitCreate">
        <el-form-item label="项目名称">
          <el-input
            v-model="newName"
            maxlength="100"
            placeholder="请输入项目名称"
            clearable
            :disabled="creating"
            @keyup.enter="submitCreate"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="creating" @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { authState, createProject, selectProject } from '@/stores/auth'
import { problemMessage } from '@/api/client'

withDefaults(defineProps<{ onboarding?: boolean }>(), { onboarding: false })

const newName = ref('')
const creating = ref(false)
const createError = ref('')
const createVisible = ref(false)

function handleSelect(value: unknown): void {
  // el-select 的 change 载荷类型随 Element Plus 版本可能是 any/联合类型，这里只接受项目 ID 字符串
  if (typeof value !== 'string') return
  // 选择即切换：store 更新 projectId 并持久化，App.vue 以 projectId 作为 router-view 的 key 重新挂载页面
  selectProject(value)
}

function openDialog(): void {
  createError.value = ''
  createVisible.value = true
}

function handleClosed(): void {
  if (!creating.value) {
    createError.value = ''
    newName.value = ''
  }
}

async function submitCreate(): Promise<void> {
  if (creating.value) return
  const name = newName.value.trim()
  if (!name) {
    createError.value = '请输入项目名称'
    return
  }
  creating.value = true
  createError.value = ''
  try {
    await createProject(name)
    newName.value = ''
    createVisible.value = false
  } catch (err) {
    // 403/400/problem detail 直接可见，不静默吞掉
    createError.value = problemMessage(err)
  } finally {
    creating.value = false
  }
}
</script>

<style scoped>
.project-switcher {
  display: flex;
  align-items: center;
  gap: 8px;
}
.project-label {
  color: #909399;
  font-size: 12px;
  white-space: nowrap;
}
.switch-alert {
  margin-bottom: 12px;
}
.project-onboarding {
  max-width: 520px;
  margin: 48px auto;
  padding: 24px;
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
}
.onboarding-title {
  margin: 0 0 8px;
  font-size: 18px;
}
.onboarding-desc {
  margin: 0 0 16px;
  color: #606266;
  font-size: 13px;
  line-height: 1.6;
}
.onboarding-alert {
  margin-bottom: 12px;
}
.onboarding-form {
  display: flex;
  gap: 8px;
  align-items: center;
}
</style>
