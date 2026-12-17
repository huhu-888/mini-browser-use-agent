/**
 * 把 client.ts 抛出的 Error 转成可读文案。
 *
 * client.ts 的异常格式固定为 `HTTP <status>: <body>`，body 是契约的 problem+json。
 * 这里负责按 code 映射中文，映射不到时退回服务端的 detail。
 */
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
