import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { ref } from 'vue'

// ---------------------------------------------------------------------------
// 1) 停表判定纯函数（runEventsLifecycle.ts）：确定性、可复跑。
// ---------------------------------------------------------------------------
const server = await createServer({
  root: fileURLToPath(new URL('../../../..', import.meta.url)),
  configFile: fileURLToPath(new URL('../../../../vite.config.ts', import.meta.url)),
  appType: 'custom',
  logLevel: 'error',
  server: { middlewareMode: true, hmr: false },
})

const realFetch = globalThis.fetch
const realWindow = globalThis.window
const storage = new Map()
globalThis.window = {
  localStorage: {
    getItem: (key) => (storage.has(key) ? storage.get(key) : null),
    setItem: (key, value) => storage.set(key, String(value)),
    removeItem: (key) => storage.delete(key),
  },
  setTimeout: (handler, timeout) => setTimeout(handler, timeout),
  clearTimeout: (handle) => clearTimeout(handle),
}

after(async () => {
  globalThis.fetch = realFetch
  if (realWindow === undefined) delete globalThis.window
  else globalThis.window = realWindow
  await server.close()
})

const { pageContainsRunFinished, shouldStopPolling } = await server.ssrLoadModule(
  '/src/composables/m3/runEventsLifecycle.ts',
)
const { useRunEvents } = await server.ssrLoadModule('/src/composables/m3/useRunEvents.ts')

const baseDecision = {
  finishedSeen: false,
  terminalConfirmed: false,
  terminalPolls: 0,
  maxTerminalPolls: 6,
}

test('pageContainsRunFinished：只认 run.finished，忽略空值与其它事件', () => {
  assert.equal(pageContainsRunFinished([{ type: 'run.started' }, { type: 'run.waiting_config' }]), false)
  assert.equal(pageContainsRunFinished([]), false)
  assert.equal(pageContainsRunFinished(null), false)
  assert.equal(pageContainsRunFinished([{ type: 'run.step' }, { type: 'run.finished' }]), true)
})

test('停表判定：已收到 run.finished 就停（无论是否已确认终态、是否还有兜底次数）', () => {
  assert.equal(shouldStopPolling({ ...baseDecision, finishedSeen: true, terminalConfirmed: true }), true)
  assert.equal(shouldStopPolling({ ...baseDecision, finishedSeen: true, terminalConfirmed: true, terminalPolls: 1 }), true)
  assert.equal(shouldStopPolling({ ...baseDecision, finishedSeen: true, terminalConfirmed: false }), true)
})

test('停表判定：终态未确认绝不因 hasMore=false 或次数多而停表', () => {
  assert.equal(
    shouldStopPolling({
      ...baseDecision,
      terminalConfirmed: false,
      terminalPolls: 999,
      pollStartedWithTerminal: false,
      pollSucceeded: true,
      lastPageHasMore: false,
    }),
    false,
  )
  assert.equal(
    shouldStopPolling({ ...baseDecision, terminalConfirmed: false, pollSucceeded: true, lastPageHasMore: false }),
    false,
  )
  assert.equal(
    shouldStopPolling({ ...baseDecision, terminalConfirmed: false, terminalPolls: 999, lastPageHasMore: false }),
    false,
  )
})

test('停表判定：未见 run.finished 时，即使终态已确认、轮询成功且 hasMore=false 也必须继续，直到 terminalPolls>=maxTerminalPolls', () => {
  const terminalPoll = {
    ...baseDecision,
    terminalConfirmed: true,
    pollStartedWithTerminal: true,
    pollSucceeded: true,
    lastPageHasMore: false,
    terminalPolls: 1,
  }
  // 旧语义下会停的组合（终态后发起、成功、hasMore=false）：现在一律必须继续（false）
  assert.equal(shouldStopPolling({ ...terminalPoll, lastPageHasMore: false }), false)
  assert.equal(shouldStopPolling({ ...terminalPoll, lastPageHasMore: true }), false)
  assert.equal(shouldStopPolling({ ...terminalPoll, lastPageHasMore: null }), false)
  // 本轮是否在终态前发起，不再影响停表：仍继续
  assert.equal(shouldStopPolling({ ...terminalPoll, pollStartedWithTerminal: false, lastPageHasMore: false }), false)
  // 未到上限（5 < 6）继续
  assert.equal(shouldStopPolling({ ...terminalPoll, terminalPolls: 5, lastPageHasMore: false }), false)
  // 达到 / 超过上限 → 兜底停，无论 hasMore 是什么
  assert.equal(shouldStopPolling({ ...terminalPoll, terminalPolls: 6, lastPageHasMore: false }), true)
  assert.equal(shouldStopPolling({ ...terminalPoll, terminalPolls: 6, lastPageHasMore: true }), true)
  assert.equal(shouldStopPolling({ ...terminalPoll, terminalPolls: 7, lastPageHasMore: null }), true)
  // 失败也一样要等到上限，届时无论成功/失败都停
  assert.equal(
    shouldStopPolling({ ...terminalPoll, pollSucceeded: false, lastPageHasMore: null, terminalPolls: 5 }),
    false,
  )
  assert.equal(
    shouldStopPolling({ ...terminalPoll, pollSucceeded: false, lastPageHasMore: null, terminalPolls: 6 }),
    true,
  )
})

test('停表判定：终态拉取失败时继续按错误重试，不会提前停表', () => {
  assert.equal(
    shouldStopPolling({
      ...baseDecision,
      terminalConfirmed: true,
      pollStartedWithTerminal: true,
      pollSucceeded: false,
      lastPageHasMore: null,
      terminalPolls: 1,
    }),
    false,
  )
})

test('停表判定：终态后兜底上限生效，避免服务端异常或事件缺失导致无限轮询', () => {
  const exhausted = {
    ...baseDecision,
    terminalConfirmed: true,
    pollStartedWithTerminal: true,
    pollSucceeded: true,
    lastPageHasMore: true,
    terminalPolls: 6,
    maxTerminalPolls: 6,
  }
  assert.equal(shouldStopPolling({ ...exhausted, terminalPolls: 5 }), false)
  assert.equal(shouldStopPolling(exhausted), true)
  // 连续空页 / hasMore=false 且没有 finished：同样只在达到上限时停
  assert.equal(shouldStopPolling({ ...exhausted, terminalPolls: 5, lastPageHasMore: false }), false)
  assert.equal(shouldStopPolling({ ...exhausted, lastPageHasMore: false }), true)
  // 即便失败，达到上限也会停
  assert.equal(shouldStopPolling({ ...exhausted, pollSucceeded: false, lastPageHasMore: null }), true)
})

test('场景推演：任务轮询先看到 STOPPED，首轮在途响应 hasMore=false 无 finished 不停，终态后下一轮收到 run.finished 才停', () => {
  let terminalConfirmed = false
  let finishedSeen = false
  let terminalPolls = 0
  const maxTerminalPolls = 6
  // 第一次 poll 在终态确认前发起（pollStartedWithTerminal=false），响应回来时只有前置事件（没有 finished），hasMore=false
  terminalPolls += terminalConfirmed ? 1 : 0
  const page1 = [{ type: 'run.started' }, { type: 'run.waiting_config' }]
  finishedSeen = pageContainsRunFinished(page1)
  terminalConfirmed = true // 任务轮询随后看到 STOPPED
  assert.equal(
    shouldStopPolling({
      ...baseDecision,
      finishedSeen,
      terminalConfirmed,
      pollStartedWithTerminal: false,
      pollSucceeded: true,
      lastPageHasMore: false,
      terminalPolls,
      maxTerminalPolls,
    }),
    false,
  )
  // 终态确认后再发起的 poll：只拿到空页且 hasMore=false，仍然不能停
  terminalPolls += 1
  const page2 = []
  finishedSeen = finishedSeen || pageContainsRunFinished(page2)
  assert.equal(
    shouldStopPolling({
      finishedSeen,
      terminalConfirmed,
      pollStartedWithTerminal: true,
      pollSucceeded: true,
      lastPageHasMore: false,
      terminalPolls,
      maxTerminalPolls,
    }),
    false,
  )
  // 再下一轮终态后发起，拿到迟到但完整的尾部 run.finished → 立即停
  terminalPolls += 1
  const page3 = [{ type: 'run.finished' }]
  finishedSeen = pageContainsRunFinished(page3)
  assert.equal(
    shouldStopPolling({
      finishedSeen,
      terminalConfirmed,
      pollStartedWithTerminal: true,
      pollSucceeded: true,
      lastPageHasMore: false,
      terminalPolls,
      maxTerminalPolls,
    }),
    true,
  )
  assert.equal(terminalPolls, 2)
})

test('场景推演：终态后连续空页 / hasMore=false 且始终没有 run.finished → 继续到 maxTerminalPolls 才兜底停', () => {
  const maxTerminalPolls = 4
  const terminalConfirmed = true
  let finishedSeen = false
  let terminalPolls = 0
  for (let i = 1; i <= maxTerminalPolls; i += 1) {
    terminalPolls += 1
    // 服务端只返回空页 / 前置事件且明确 hasMore=false，末尾始终没有 run.finished
    finishedSeen = finishedSeen || pageContainsRunFinished([])
    const stop = shouldStopPolling({
      finishedSeen,
      terminalConfirmed,
      pollStartedWithTerminal: true,
      pollSucceeded: true,
      lastPageHasMore: false,
      terminalPolls,
      maxTerminalPolls,
    })
    assert.equal(stop, i >= maxTerminalPolls, `第 ${i} 次终态轮询的停表判定`)
  }
})

// ---------------------------------------------------------------------------
// 2) useRunEvents 集成：用 mock fetch + 真实定时器驱动 composable。
// ---------------------------------------------------------------------------
function makeEvent(seq, type) {
  return { runId: 'run-1', seq, type, at: `2026-01-01T00:00:0${seq}Z` }
}

for (const [name, page] of [
  ['游标停滞', { runId: 'run-1', items: [], nextAfterSeq: 0, hasMore: true }],
  ['运行不匹配', { runId: 'other', items: [makeEvent(1, 'run.finished')], nextAfterSeq: 1, hasMore: false }],
  ['页尾混入其他运行', { runId: 'run-1', items: [
    makeEvent(1, 'run.started'), { ...makeEvent(2, 'run.finished'), runId: 'other' },
  ], nextAfterSeq: 2, hasMore: false }],
  ['游标跳过未收到的事件', { runId: 'run-1', items: [makeEvent(1, 'run.started')], nextAfterSeq: 3, hasMore: false }],
  ['分页内容缺失', { runId: 'run-1', items: null, nextAfterSeq: 9, hasMore: false }],
]) {
  test('异常事件页只请求一次并从原游标恢复，' + name, async t => {
    const cursors = []
    t.mock.method(globalThis, 'fetch', async url => {
      cursors.push(new URL(url, 'http://localhost').searchParams.get('afterSeq'))
      return response(200, cursors.length === 1 ? page : {
        runId: 'run-1', items: [makeEvent(1, 'run.finished')], nextAfterSeq: 1, hasMore: false,
      })
    })
    const stream = useRunEvents(ref('run-1'), { intervalMs: 30_000 })
    t.after(stream.stop)
    await new Promise(resolve => setImmediate(resolve))
    assert.deepEqual(cursors, ['0'])
    assert.ok(stream.error.value)
    assert.equal(stream.caughtUp.value, false)
    assert.equal(stream.lastSeq.value, 0)
    assert.deepEqual(stream.events.value, [])
    stream.refreshNow()
    await new Promise(resolve => setImmediate(resolve))
    assert.deepEqual(cursors, ['0', '0'])
    assert.equal(stream.lastSeq.value, 1)
    assert.equal(stream.polling.value, false)
    assert.equal(stream.error.value, null)
  })
}

test('服务持续返回没有进展的分页时，每轮只发一次请求并等待重试', async t => {
  let requests = 0
  t.mock.method(globalThis, 'fetch', async () => {
    requests++
    return response(200, { runId: 'run-1', items: [], nextAfterSeq: 0, hasMore: true })
  })
  const stream = useRunEvents(ref('run-1'), { intervalMs: 30_000 })
  t.after(stream.stop)
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(requests, 1)
  assert.equal(stream.loading.value, false)
  assert.equal(stream.polling.value, true)
  assert.equal(stream.lastSeq.value, 0)
  assert.ok(stream.error.value)
})

function response(status, body) {
  const payload = typeof body === 'string' ? body : JSON.stringify(body)
  return { ok: status >= 200 && status < 300, status, text: async () => payload }
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

async function waitFor(condition, message, timeoutMs = 2000) {
  const deadline = Date.now() + timeoutMs
  while (!condition()) {
    if (Date.now() > deadline) throw new Error(`waitFor timeout: ${message}`)
    await sleep(2)
  }
}

function parseAfterSeq(url) {
  return new URL(String(url), 'http://localhost').searchParams.get('afterSeq')
}

test('历史分页出错时仍交付已验证的页，从正确游标重试，不修改旧数组', async t => {
  const cursors = [], batches = []
  let firstSnapshot
  t.mock.method(globalThis, 'fetch', async url => {
    cursors.push(parseAfterSeq(url))
    const attempt = cursors.length
    if (attempt === 3) return response(500, { code: 'internal' })
    const seq = attempt === 4 ? 3 : attempt
    return response(200, { runId: 'run-1', items: [makeEvent(seq, seq === 3 ? 'run.finished' : 'run.step.start')],
      nextAfterSeq: seq, hasMore: seq < 3 })
  })
  const api = useRunEvents(ref('run-1'), {
    intervalMs: 30_000,
    onNewEvents(batch) {
      firstSnapshot ??= api.events.value
      batches.push(batch.map(e => e.seq))
    },
  })
  t.after(api.stop)
  await waitFor(() => !api.loading.value, 'third page failed')
  assert.ok(api.error.value)
  assert.equal(api.lastSeq.value, 2)
  assert.deepEqual(api.events.value.map(e => e.seq), [1, 2])
  api.refreshNow()
  await waitFor(() => !api.polling.value, 'resume from last good page')
  assert.deepEqual(firstSnapshot.map(e => e.seq), [1])
  assert.deepEqual(cursors, ['0', '1', '2', '2'])
  assert.deepEqual(batches, [[1], [2], [3]])
  assert.deepEqual(api.events.value.map(e => e.seq), [1, 2, 3])
})

test('慢请求不会挡住已验证的历史页，切换任务后迟到的数据和定时器不会串入新运行', async t => {
  const runId = ref('run-1')
  let unblock
  const delivered = []
  t.mock.method(globalThis, 'fetch', async url => {
    if (String(url).includes('run-2')) {
      return response(200, { runId: 'run-2', items: [{ ...makeEvent(1, 'run.finished'), runId: 'run-2' }],
        nextAfterSeq: 1, hasMore: false })
    }
    const seq = Number(parseAfterSeq(url)) + 1
    if (seq === 3) await new Promise(resolve => { unblock = resolve })
    return response(200, { runId: 'run-1', items: [makeEvent(seq, 'run.step.start')],
      nextAfterSeq: seq, hasMore: seq < 3 })
  })
  const api = useRunEvents(runId, { onNewEvents: batch => delivered.push(batch[0].runId) })
  t.after(api.stop)
  await waitFor(() => api.lastSeq.value === 2 && !!unblock, 'flush while waiting for page 3')
  assert.equal(api.loading.value, true)
  runId.value = 'run-2'
  await waitFor(() => api.caughtUp.value, 'second run finished')
  unblock()
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(delivered, ['run-1', 'run-1', 'run-2'])
  assert.deepEqual(api.events.value.map(e => e.runId), ['run-2'])
  assert.equal(api.lastSeq.value, 1)
})

test('useRunEvents：终态先到、首轮在途响应 hasMore=false 缺 run.finished → 后续空页也不停，直到迟到 run.finished 才停', async () => {
  let terminal = false
  let fetchCount = 0
  const urls = []
  const batches = []
  let pollingWhileEmptyPages = null
  let seenFirstRequest
  const firstRequest = new Promise((resolve) => {
    seenFirstRequest = resolve
  })
  let releaseFirst

  globalThis.fetch = (url) => {
    urls.push(String(url))
    fetchCount += 1
    if (fetchCount === 1) {
      seenFirstRequest(String(url))
      return new Promise((resolve) => {
        releaseFirst = () => resolve(
          response(200, {
            items: [makeEvent(1, 'run.started'), makeEvent(2, 'run.waiting_config')],
            nextAfterSeq: 2,
            hasMore: false,
          }),
        )
      })
    }
    // 终态已确认，但 run.finished 还没写入：服务端连续返回空页且 hasMore=false
    if (fetchCount === 2 || fetchCount === 3) {
      if (fetchCount === 3) pollingWhileEmptyPages = api.polling.value
      return Promise.resolve(
        response(200, { items: [], nextAfterSeq: 2, hasMore: false }),
      )
    }
    // 迟到的尾部事件终于落库
    return Promise.resolve(
      response(200, {
        items: [makeEvent(3, 'run.finished')],
        nextAfterSeq: 3,
        hasMore: false,
      }),
    )
  }

  const runId = ref('run-1')
  const api = useRunEvents(runId, {
    intervalMs: 5,
    limit: 200,
    maxTerminalPolls: 5,
    isTerminal: () => terminal,
    onNewEvents: (batch) => batches.push(batch.map((e) => e.seq)),
  })
  await firstRequest
  // 模拟任务轮询先看到终态：此时首轮事件请求仍在途，且它发起时还不是终态
  terminal = true
  releaseFirst()

  await waitFor(() => api.polling.value === false, 'polling should stop after the late run.finished arrives')
  // 第 1 轮在途响应 + 2 轮空页（hasMore=false）+ 第 4 轮拿到 run.finished
  assert.equal(fetchCount, 4)
  assert.equal(pollingWhileEmptyPages, true, '拿到空页 hasMore=false 后仍应保持轮询')
  assert.deepEqual(api.events.value.map((e) => e.seq), [1, 2, 3])
  assert.equal(api.events.value[2].type, 'run.finished')
  assert.equal(api.lastSeq.value, 3)
  assert.equal(api.deliveredOnce.value, true)
  assert.deepEqual(batches, [[1, 2], [3]])
  assert.deepEqual(urls.map(parseAfterSeq), ['0', '2', '2', '2'])

  // 停表后不再有新请求
  await sleep(40)
  assert.equal(fetchCount, 4)
  api.stop()
})

test('useRunEvents：终态后连续空页且 hasMore=false、始终没有 run.finished → 不停表，直到 maxTerminalPolls 才兜底停', async () => {
  let fetchCount = 0
  const afterSeqs = []
  globalThis.fetch = (url) => {
    fetchCount += 1
    afterSeqs.push(parseAfterSeq(url))
    if (fetchCount === 1) {
      return Promise.resolve(
        response(200, {
          items: [makeEvent(1, 'run.started'), makeEvent(2, 'run.waiting_config')],
          nextAfterSeq: 2,
          hasMore: false,
        }),
      )
    }
    return Promise.resolve(response(200, { items: [], nextAfterSeq: 2, hasMore: false }))
  }
  const runId = ref('run-1')
  const api = useRunEvents(runId, {
    intervalMs: 5,
    isTerminal: () => true,
    maxTerminalPolls: 4,
  })
  await waitFor(() => api.polling.value === false, 'polling should stop only when maxTerminalPolls is exhausted')
  assert.equal(fetchCount, 4, '终态后最多发起 maxTerminalPolls 次轮询')
  assert.deepEqual(afterSeqs, ['0', '2', '2', '2'])
  assert.deepEqual(api.events.value.map((e) => e.seq), [1, 2])
  assert.equal(api.deliveredOnce.value, true)
  assert.equal(api.error.value, null)
  // 兜底停表后不再有新请求
  await sleep(40)
  assert.equal(fetchCount, 4)
  api.stop()
})

test('useRunEvents：已收到 run.finished 立即停表，不再等待兜底次数', async () => {
  let fetchCount = 0
  globalThis.fetch = () => {
    fetchCount += 1
    return Promise.resolve(
      response(200, {
        items: [makeEvent(1, 'run.started'), makeEvent(2, 'run.finished')],
        nextAfterSeq: 2,
        hasMore: false,
      }),
    )
  }
  const runId = ref('run-1')
  const api = useRunEvents(runId, {
    intervalMs: 5,
    isTerminal: () => false,
    maxTerminalPolls: 10,
  })
  await waitFor(() => api.polling.value === false, 'polling should stop immediately after run.finished')
  assert.equal(fetchCount, 1)
  assert.deepEqual(api.events.value.map((e) => e.seq), [1, 2])
  await sleep(40)
  assert.equal(fetchCount, 1)
  api.stop()
})

test('useRunEvents：非终态时 hasMore=false / 空页不会停表，持续轮询直到 stop()', async () => {
  let fetchCount = 0
  globalThis.fetch = () => {
    fetchCount += 1
    return Promise.resolve(
      response(200, {
        items: fetchCount === 1 ? [makeEvent(1, 'run.started')] : [],
        nextAfterSeq: fetchCount === 1 ? 1 : 1,
        hasMore: false,
      }),
    )
  }
  const runId = ref('run-1')
  const api = useRunEvents(runId, {
    intervalMs: 5,
    isTerminal: () => false,
    maxTerminalPolls: 2,
  })
  await waitFor(() => fetchCount >= 4, 'non-terminal polling should continue despite hasMore=false')
  assert.equal(api.polling.value, true)
  assert.equal(api.error.value, null)
  assert.deepEqual(api.events.value.map((e) => e.seq), [1])
  const countAtStop = fetchCount
  api.stop()
  await sleep(40)
  assert.equal(fetchCount, countAtStop, 'stop() 后不再轮询')
  assert.equal(api.polling.value, false)
})

test('useRunEvents：在途响应缺 finished 且 hasMore=false，后续终态轮询持续失败 → 受 maxTerminalPolls 兜底不会无限轮询', async () => {
  let terminal = false
  let fetchCount = 0
  let seenFirstRequest
  const firstRequest = new Promise((resolve) => {
    seenFirstRequest = resolve
  })
  let releaseFirst
  globalThis.fetch = () => {
    fetchCount += 1
    if (fetchCount === 1) {
      seenFirstRequest()
      return new Promise((resolve) => {
        releaseFirst = () => resolve(
          response(200, { items: [makeEvent(1, 'run.started')], nextAfterSeq: 1, hasMore: false }),
        )
      })
    }
    return Promise.resolve(response(503, { status: 503, title: 'Service Unavailable' }))
  }

  const runId = ref('run-1')
  const errors = []
  const api = useRunEvents(runId, {
    intervalMs: 2,
    errorRetryMs: 2,
    maxTerminalPolls: 3,
    isTerminal: () => terminal,
    onError: (err) => errors.push(err),
  })
  await firstRequest
  terminal = true
  releaseFirst()
  await waitFor(() => api.polling.value === false, 'polling should stop at maxTerminalPolls', 4000)
  // 首轮（终态前发起）+ 终态后最多 3 轮（均失败）
  assert.equal(fetchCount, 4)
  assert.equal(errors.length, 3)
  assert.equal(api.deliveredOnce.value, true)
  assert.deepEqual(api.events.value.map((e) => e.seq), [1])
  assert.equal(api.error.value?.status, 503)
  await sleep(40)
  assert.equal(fetchCount, 4)
  api.stop()
})

test('useRunEvents：跨页/跨轮 seq 去重、升序、最新 seq 与 hasMore 连续拉取保持正确', async () => {
  const pages = [
    { items: [makeEvent(3, 'run.step'), makeEvent(1, 'run.started'), makeEvent(1, 'run.started')], nextAfterSeq: 3, hasMore: true },
    { items: [makeEvent(2, 'run.step'), makeEvent(3, 'run.step')], nextAfterSeq: 3, hasMore: false },
    { items: [makeEvent(5, 'run.step'), makeEvent(4, 'run.waiting_config'), makeEvent(5, 'run.step')], nextAfterSeq: 5, hasMore: false },
  ]
  const afterSeqs = []
  let fetchCount = 0
  globalThis.fetch = (url) => {
    afterSeqs.push(parseAfterSeq(url))
    const page = pages[Math.min(fetchCount, pages.length - 1)]
    fetchCount += 1
    return Promise.resolve(response(200, page))
  }

  const runId = ref('run-1')
  const batches = []
  const api = useRunEvents(runId, {
    intervalMs: 5,
    isTerminal: () => false,
    onNewEvents: (batch) => batches.push(batch.map((e) => e.seq)),
  })
  await waitFor(() => api.events.value.length === 5, 'all deduped events delivered')
  assert.deepEqual(api.events.value.map((e) => e.seq), [1, 2, 3, 4, 5])
  assert.equal(api.lastSeq.value, 5)
  // 等待第三轮（第三页 hasMore=false）结束；非终态下 hasMore=false 不停止轮询
  await waitFor(() => fetchCount >= 4, 'polling continues after hasMore=false without terminal')
  assert.equal(api.polling.value, true, '终态未确认时继续轮询')
  api.stop()
  assert.equal(api.polling.value, false)
  const countAfterStop = fetchCount
  await sleep(40)
  assert.equal(fetchCount, countAfterStop, 'stop() 后不再轮询')
  assert.deepEqual(afterSeqs.slice(0, 3), ['0', '3', '3'])
  assert.deepEqual(batches.slice(0, 3), [[1, 3], [2], [4, 5]])
})
