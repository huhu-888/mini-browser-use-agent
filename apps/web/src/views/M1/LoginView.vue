<template>
  <div class="login-page">
    <el-card class="login-card" shadow="never">
      <template #header>
        <div class="page-head">
          <span class="page-title">{{ isRegister ? '注册账号' : '登录' }}</span>
          <el-tag size="small" type="info">M1 · C1</el-tag>
        </div>
      </template>

      <el-alert
        v-if="errorText"
        :title="errorText"
        type="error"
        :closable="false"
        show-icon
        class="notice"
      />
      <el-alert
        v-if="okText"
        :title="okText"
        type="success"
        :closable="false"
        show-icon
        class="notice"
      />

      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        @submit.prevent="submit"
      >
        <el-form-item label="邮箱" prop="email">
          <el-input
            v-model="form.email"
            placeholder="you@example.com"
            autocomplete="username"
            clearable
          />
        </el-form-item>

        <el-form-item label="密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            :autocomplete="isRegister ? 'new-password' : 'current-password'"
            placeholder="8–72 位可见字符"
            @keyup.enter="submit"
          />
        </el-form-item>

        <el-form-item v-if="isRegister" label="显示名（可选）">
          <el-input v-model="form.displayName" maxlength="50" placeholder="最多 50 字" />
        </el-form-item>

        <el-button type="primary" class="submit" :loading="loading" native-type="submit">
          {{ isRegister ? '注册' : '登录' }}
        </el-button>
      </el-form>

      <div class="switch">
        <el-link type="primary" :underline="false" @click="toggleMode">
          {{ isRegister ? '已有账号？去登录' : '没有账号？去注册' }}
        </el-link>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
/**
 * 登录 / 注册页（M1 · 契约 C1）。
 *
 * 写入侧职责：登录成功后调 setToken()，再拉一次 GET /projects 决定 X-Project-Id，
 * 调 setProjectId()。读侧与请求头自动注入由 @/api/session + client.ts 完成。
 */
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { request } from '@/api/client'
import { setProjectId, setToken } from '@/api/session'
import { problemText } from './problem'

interface LoginResponse {
  token: string
  tokenType: string
  expiresIn: number
  user: { id: number; email: string; displayName?: string | null }
}

interface ProjectList {
  items: Array<{ id: string; name: string; role: string }>
}

const router = useRouter()
const route = useRoute()

const formRef = ref<FormInstance>()
const loading = ref(false)
const isRegister = ref(false)
const errorText = ref('')
const okText = ref('')

const form = reactive({
  email: '',
  password: '',
  displayName: '',
})

/**
 * 进登录页先清空本地会话。
 *
 * client.ts 会给所有请求注入 Authorization。如果 localStorage 里还留着过期的 token，
 * 连 /auth/login 和 /auth/register 都会被 BearerTokenAuthenticationFilter 拦成 401
 * ——它们虽然在白名单里，但"带了无效凭证"会先被拒。
 * 实测：登录接口带一个假 Bearer 头 → 401；不带 → 200。
 */
onMounted(() => {
  setToken(null)
  setProjectId(null)
})

const rules: FormRules = {
  email: [
    { required: true, message: '请输入邮箱', trigger: 'blur' },
    { type: 'email', message: '邮箱格式不正确', trigger: 'blur' },
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 8, max: 72, message: '密码长度需为 8–72 位', trigger: 'blur' },
  ],
}

function toggleMode() {
  isRegister.value = !isRegister.value
  errorText.value = ''
  okText.value = ''
}

/** 登录成功后决定去哪：没有项目时先去建项目，否则优先回到被守卫拦下的页面。 */
function nextTarget(projectCount: number): string {
  // 没有任何项目时，其他模块的接口都会因为缺 X-Project-Id 返回 403，
  // 先把用户送到设置页建项目，比回到来源页更有意义。
  if (projectCount === 0) {
    return '/settings'
  }
  const redirect = route.query.redirect
  if (typeof redirect === 'string' && redirect.startsWith('/') && redirect !== '/login') {
    return redirect
  }
  return '/'
}

async function submit() {
  if (!formRef.value) {
    return
  }
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) {
    return
  }

  loading.value = true
  errorText.value = ''
  okText.value = ''

  try {
    if (isRegister.value) {
      await request('/auth/register', {
        method: 'POST',
        body: JSON.stringify({
          email: form.email,
          password: form.password,
          displayName: form.displayName.trim() || undefined,
        }),
      })
      isRegister.value = false
      form.password = ''
      okText.value = '注册成功，请用刚设置的密码登录'
      return
    }

    const resp = await request<LoginResponse>('/auth/login', {
      method: 'POST',
      body: JSON.stringify({ email: form.email, password: form.password }),
    })

    // 必须先落 token，下面的 GET /projects 才会被 client.ts 注入 Authorization。
    setToken(resp.token)

    const projects = await request<ProjectList>('/projects')
    setProjectId(projects.items[0]?.id ?? null)

    if (projects.items.length === 0) {
      ElMessage.warning('账号下还没有项目，先创建一个')
    }
    await router.replace(nextTarget(projects.items.length))
  } catch (err) {
    // 登录中途失败时不要把半截会话留在本地。
    setToken(null)
    setProjectId(null)
    errorText.value = problemText(err)
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding: 48px 16px;
}

.login-card {
  width: 100%;
  max-width: 420px;
}

.page-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.page-title {
  font-size: 16px;
  font-weight: 600;
}

.notice {
  margin-bottom: 16px;
}

.submit {
  width: 100%;
}

.switch {
  margin-top: 16px;
  text-align: center;
}
</style>
