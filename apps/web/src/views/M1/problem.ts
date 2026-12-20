/**
 * 把 client.ts 抛出的错误转成可读文案。
 *
 * 优先走 `ApiError.code`：client.ts 现在抛的是 ApiError(status, code, detail)，
 * message 只是服务端 detail 原文，不再带 `HTTP <status>: <body>` 前缀。
 * 按 code 映射中文，映射不到时退回 detail。
 *
 * 下面的字符串解析分支保留给仍抛 `HTTP <status>: <body>` 的调用方
 * （M3 的 api/m3/http.ts 有自己的 Error 类型），不依赖 client.ts 的内部格式。
 */
import { ApiError } from '@/api/client'

const CODE_TEXT: Record<string, string> = {
  'auth-invalid-credentials': '邮箱或密码不正确',
  'auth-email-taken': '该邮箱已注册，请直接登录',
  'auth-too-many-attempts': '尝试过于频繁，请稍后再试',
  'invalid-argument': '输入内容不符合契约要求',
  'unauthenticated': '登录已失效，请重新登录',
  'project-mismatch': '当前账号不属于该项目',
  'internal': '服务异常，请稍后重试',
}

export function problemText(err: unknown): string {
  if (err instanceof ApiError) {
    if (err.code && CODE_TEXT[err.code]) {
      return CODE_TEXT[err.code]
    }
    return err.message || '服务异常，请稍后重试'
  }
  const raw = err instanceof Error ? err.message : String(err)
  const idx = raw.indexOf('{')
  if (idx >= 0) {
    try {
      const body = JSON.parse(raw.slice(idx)) as { code?: string; detail?: string }
      if (body.code && CODE_TEXT[body.code]) {
        return CODE_TEXT[body.code]
      }
      if (body.detail) {
        return body.detail
      }
    } catch {
      // body 不是 JSON，按原文返回
    }
  }
  return raw
}
