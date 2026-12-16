<template>
  <div class="login-page">
    <el-card class="login-card" shadow="never">
      <h2 class="login-title">Mini Browser Use Agent</h2>
      <p class="login-subtitle">{{ isRegister ? '注册新账号' : '登录你的账号' }}</p>

      <el-alert
        v-if="authState.notice && !successText && !errorText"
        class="login-alert"
        type="warning"
        :title="authState.notice"
        :closable="false"
        show-icon
      />
      <el-alert v-if="successText" class="login-alert" type="success" :title="successText" :closable="false" show-icon />
      <el-alert v-if="errorText" class="login-alert" type="error" :title="errorText" :closable="false" show-icon />

      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        @submit.prevent="handleSubmit"
      >
        <el-form-item label="邮箱" prop="email">
          <el-input
            v-model="form.email"
            type="email"
            name="email"
            autocomplete="username"
            placeholder="name@example.com"
            clearable
          />
        </el-form-item>

        <el-form-item v-if="isRegister" label="显示昵称（可选）" prop="displayName">
          <el-input
            v-model="form.displayName"
            name="displayName"
            maxlength="64"
            placeholder="不填则显示邮箱"
            clearable
          />
        </el-form-item>

        <el-form-item label="密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            name="password"
            show-password
            :autocomplete="isRegister ? 'new-password' : 'current-password'"
            :placeholder="isRegister ? '8-72 位 ASCII 可见字符（不含空格）' : '请输入密码'"
          />
        </el-form-item>

        <el-form-item v-if="isRegister" label="确认密码" prop="confirmPassword">
          <el-input
            v-model="form.confirmPassword"
            type="password"
            name="confirmPassword"
            show-password
            autocomplete="new-password"
            placeholder="再次输入密码"
          />
        </el-form-item>

        <el-button type="primary" native-type="submit" :loading="submitting" class="login-submit">
          {{ isRegister ? '注册并登录' : '登录' }}
        </el-button>

        <div class="login-switch">
          <span>{{ isRegister ? '已有账号？' : '还没有账号？' }}</span>
          <el-button link type="primary" :disabled="submitting" @click="switchMode">
            {{ isRegister ? '去登录' : '去注册' }}
          </el-button>
        </div>
      </el-form>

      <p class="login-hint">登录后可在页面顶部切换或创建项目；项目内数据按当前所选项目隔离。</p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import {
  authState,
  clearAuthNotice,
  login,
  register,
  resolvePostLoginPath,
} from '@/stores/auth'
import { problemMessage } from '@/api/client'

const route = useRoute()
const router = useRouter()

const formRef = ref<FormInstance>()
const isRegister = ref(false)
const submitting = ref(false)
const errorText = ref('')
const successText = ref('')

const form = reactive({
  email: '',
  password: '',
  displayName: '',
  confirmPassword: '',
})

const PASSWORD_PATTERN = /^[\x21-\x7e]{8,72}$/

// 规则用函数式校验器：注册密码规则按契约（8–72 位 ASCII 可见字符、不含空格）在提交前拦截，服务端仍会兜底校验
const rules: FormRules = {
  email: [
    { required: true, message: '请输入邮箱', trigger: 'blur' },
    { type: 'email', message: '邮箱格式不正确', trigger: ['blur', 'change'] },
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (!isRegister.value) {
          callback()
          return
        }
        if (typeof value !== 'string' || !PASSWORD_PATTERN.test(value)) {
          callback(new Error('密码需为 8-72 位 ASCII 可见字符（不含空格）'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
  confirmPassword: [
    {
      validator: (_rule, value, callback) => {
        if (!isRegister.value) {
          callback()
          return
        }
        if (!value) {
          callback(new Error('请再次输入密码'))
          return
        }
        if (value !== form.password) {
          callback(new Error('两次输入的密码不一致'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
}

function switchMode(): void {
  if (submitting.value) return
  isRegister.value = !isRegister.value
  errorText.value = ''
  successText.value = ''
  clearAuthNotice()
  form.password = ''
  form.confirmPassword = ''
  formRef.value?.clearValidate()
}

async function handleSubmit(): Promise<void> {
  if (submitting.value) return
  const formEl = formRef.value
  if (!formEl) return

  errorText.value = ''
  successText.value = ''
  clearAuthNotice()

  const valid = await formEl.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    const email = form.email.trim()
    const password = form.password
    if (isRegister.value) {
      const displayName = form.displayName.trim()
      if (displayName) {
        await register({ email, password, displayName })
      } else {
        await register({ email, password })
      }
      successText.value = '注册成功，正在登录…'
    }
    await login({ email, password })
    successText.value = isRegister.value ? '注册成功，已自动登录' : '登录成功'
    await router.replace(resolvePostLoginPath(route.query.redirect))
  } catch (err) {
    successText.value = ''
    errorText.value = problemMessage(err)
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.login-page {
  display: flex;
  justify-content: center;
  padding: 48px 16px;
}
.login-card {
  width: 420px;
  max-width: 100%;
}
.login-title {
  margin: 0 0 4px;
  font-size: 20px;
}
.login-subtitle {
  margin: 0 0 16px;
  color: #909399;
  font-size: 13px;
}
.login-alert {
  margin-bottom: 12px;
}
.login-submit {
  width: 100%;
}
.login-switch {
  margin-top: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  font-size: 13px;
  color: #606266;
}
.login-hint {
  margin: 16px 0 0;
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
</style>
