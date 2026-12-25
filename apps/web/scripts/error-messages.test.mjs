import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

// 直接复用应用的 Vite 配置（含 @ 与 @contracts 别名）加载 TS 模块，不引入额外测试依赖。
const server = await createServer({
  root: fileURLToPath(new URL('..', import.meta.url)),
  configFile: fileURLToPath(new URL('../vite.config.ts', import.meta.url)),
  appType: 'custom',
  logLevel: 'error',
  server: { middlewareMode: true },
})

let passed = 0
function test(name, fn) {
  fn()
  passed += 1
  console.log(`ok ${passed} - ${name}`)
}

try {
  const { ApiError } = await server.ssrLoadModule('/src/api/m3/http.ts')
  const { actionErrorFeedback, apiErrorMessage } = await server.ssrLoadModule('/src/views/M3/errorMessages.ts')

  const apiError = (status, code, detail) => {
    const problem = { status, code, detail }
    return new ApiError(status, JSON.stringify(problem), problem)
  }
  const detailFeedback = (fallback, refreshHint) => ({ notFoundFallback: '任务不存在或已被删除', refreshHint })

  test('409 未停在安全点：展示服务端 detail 并触发刷新', () => {
    const err = apiError(409, 'session-state-conflict', 'Agent 未停在安全点，请刷新后重试')
    assert.equal(apiErrorMessage(err), 'Agent 未停在安全点，请刷新后重试')
    assert.deepEqual(
      actionErrorFeedback(err, '接管失败', detailFeedback('接管失败', '已为你刷新最新状态，请确认后重试。')),
      {
        message: '接管失败：Agent 未停在安全点，请刷新后重试。已为你刷新最新状态，请确认后重试。',
        refresh: true,
      },
    )
  })

  test('409 controlVersion 过期：确认页展示具体原因并触发刷新', () => {
    const err = apiError(409, 'session-version-conflict', 'controlVersion 已过期，请刷新后重试')
    assert.deepEqual(
      actionErrorFeedback(err, '批准失败', {
        notFoundFallback: '任务或运行不存在',
        refreshHint: '已为你刷新最新状态，请核对最新的确认请求后再操作。',
      }),
      {
        message: '批准失败：controlVersion 已过期，请刷新后重试。已为你刷新最新状态，请核对最新的确认请求后再操作。',
        refresh: true,
      },
    )
  })

  test('409 缺少 detail：回退静态码表，仍触发刷新', () => {
    const err = apiError(409, 'session-version-conflict', undefined)
    assert.deepEqual(
      actionErrorFeedback(err, '归还控制失败', detailFeedback('归还控制失败', '已为你刷新最新状态，请确认后重试。')),
      {
        message: '归还控制失败：状态已变化，请刷新后重试。已为你刷新最新状态，请确认后重试。',
        refresh: true,
      },
    )
  })

  test('internal 等非受控码不展示服务端技术 detail', () => {
    const err = apiError(500, 'internal', 'java.lang.IllegalStateException: session mirror mismatch')
    assert.equal(apiErrorMessage(err), '服务内部错误，请稍后重试')
    assert.deepEqual(
      actionErrorFeedback(err, '停止任务失败', detailFeedback('停止任务失败', '已为你刷新最新状态，请确认后重试。')),
      { message: '停止任务失败：服务内部错误，请稍后重试', refresh: false },
    )
  })

  test('409 未知码、无码或 internal：不展示服务端技术 detail，仍触发刷新', () => {
    const options = detailFeedback('未知兜底', '已为你刷新最新状态，请确认后重试。')
    const expected = {
      message: '接管失败：状态已变化，请刷新后重试。已为你刷新最新状态，请确认后重试。',
      refresh: true,
    }
    assert.deepEqual(
      actionErrorFeedback(apiError(409, 'unexpected-conflict', 'java.lang.IllegalStateException: mirror lock'), '接管失败', options),
      expected,
    )
    const noCode = new ApiError(409, '{"status":409,"detail":"upstream gateway conflict"}', {
      status: 409,
      detail: 'upstream gateway conflict',
    })
    assert.deepEqual(actionErrorFeedback(noCode, '接管失败', options), expected)
    assert.deepEqual(
      actionErrorFeedback(apiError(409, 'internal', 'NullPointerException at Stack.java:42'), '接管失败', options),
      { message: '接管失败：服务内部错误，请稍后重试。已为你刷新最新状态，请确认后重试。', refresh: true },
    )
  })

  test('invalid-argument 保持原行为：优先使用服务端 detail', () => {
    const err = apiError(400, 'invalid-argument', 'reject 必须填写 note 说明原因')
    assert.equal(apiErrorMessage(err, '请求失败'), 'reject 必须填写 note 说明原因')
  })

  test('404 保持原行为：静态码表优先并触发刷新', () => {
    const err = apiError(404, 'run-not-found', '运行不存在或不属于当前项目')
    assert.deepEqual(
      actionErrorFeedback(err, '接管失败', detailFeedback('任务不存在或已被删除', '已为你刷新最新状态，请确认后重试。')),
      { message: '接管失败：任务运行记录不存在', refresh: true },
    )
  })

  test('非 404/409 不触发刷新', () => {
    const err = apiError(400, 'invalid-argument', 'reason 只能是 user / system / deadline')
    assert.deepEqual(
      actionErrorFeedback(err, '停止任务失败', detailFeedback('任务不存在或已被删除', '已为你刷新最新状态，请确认后重试。')),
      { message: '停止任务失败：reason 只能是 user / system / deadline', refresh: false },
    )
  })

  console.log(`\n${passed} error-message checks passed.`)
} finally {
  await server.close()
}
