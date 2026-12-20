import type { RunTaskRequest } from '@contracts/types'

/** 创建任务时的运行限制表单（均为数字输入，空值不允许提交）。 */
export interface LimitFormValue {
  maxSteps: number | null
  deadlineSeconds: number | null
  budgetTokens: number | null
}

export type LimitField = keyof LimitFormValue
export type LimitFormErrors = Partial<Record<LimitField, string>>

export interface LimitRule {
  field: LimitField
  label: string
  unit: string
  min: number
  max: number
  defaultValue: number
  hint: string
}

/** 与契约 RunTaskRequest 的校验范围保持一致（defaults: 30 / 600 / 200000）。 */
export const LIMIT_RULES: LimitRule[] = [
  { field: 'maxSteps', label: '最大步数', unit: '步', min: 1, max: 60, defaultValue: 30, hint: '1–60 的整数，超过步数上限任务失败（LIMIT_STEPS）' },
  { field: 'deadlineSeconds', label: '时长上限', unit: '秒', min: 60, max: 3600, defaultValue: 600, hint: '60–3600 秒，超过总时长任务失败（LIMIT_TIME）' },
  { field: 'budgetTokens', label: 'Token 预算', unit: 'tokens', min: 10000, max: 2000000, defaultValue: 200000, hint: '10000–2000000，超过预算任务失败（LIMIT_BUDGET）' },
]

export function defaultLimitForm(): LimitFormValue {
  return { maxSteps: 30, deadlineSeconds: 600, budgetTokens: 200000 }
}

function checkField(value: number | null, rule: LimitRule): string {
  if (value === null || value === undefined || Number.isNaN(value)) return `请输入${rule.label}`
  if (!Number.isFinite(value) || !Number.isInteger(value)) return `${rule.label}必须是整数`
  if (value < rule.min || value > rule.max) return `${rule.label}范围 ${rule.min}–${rule.max}`
  return ''
}

export function validateLimitForm(value: LimitFormValue): LimitFormErrors {
  const errors: LimitFormErrors = {}
  for (const rule of LIMIT_RULES) {
    const message = checkField(value[rule.field], rule)
    if (message) errors[rule.field] = message
  }
  return errors
}

export interface LimitFormPayload {
  maxSteps: number
  deadlineSeconds: number
  budgetTokens: number
}

/**
 * 校验通过后转成请求字段；未通过返回 null（调用方负责展示校验错误并中止提交）。
 */
export function buildLimitPayload(value: LimitFormValue): LimitFormPayload | null {
  const errors = validateLimitForm(value)
  if (Object.keys(errors).length > 0) return null
  if (value.maxSteps === null || value.deadlineSeconds === null || value.budgetTokens === null) return null
  return {
    maxSteps: value.maxSteps,
    deadlineSeconds: value.deadlineSeconds,
    budgetTokens: value.budgetTokens,
  }
}

/** 用于把限制字段合并进 RunTaskRequest。 */
export function withLimits(payload: LimitFormPayload): Pick<RunTaskRequest, 'maxSteps' | 'deadlineSeconds' | 'budgetTokens'> {
  return { maxSteps: payload.maxSteps, deadlineSeconds: payload.deadlineSeconds, budgetTokens: payload.budgetTokens }
}

/** 把 el-input 抛出的原始值（字符串/数字/null）归一为 number | null。 */
export function parseLimitInput(raw: unknown): number | null {
  if (raw === null || raw === undefined) return null
  if (typeof raw === 'number') return Number.isFinite(raw) ? raw : null
  const text = String(raw).trim()
  if (text === '') return null
  const num = Number(text)
  return Number.isFinite(num) ? num : null
}
