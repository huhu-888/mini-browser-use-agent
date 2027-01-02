import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { createRenderer, nextTick, ref } from 'vue'
import { routerKey } from 'vue-router'

const server = await createServer({
  root: fileURLToPath(new URL('../../../..', import.meta.url)),
  configFile: fileURLToPath(new URL('../../../../vite.config.ts', import.meta.url)),
  appType: 'custom',
  logLevel: 'error',
  server: { middlewareMode: true, hmr: false },
})
after(() => server.close())
const { readScreenshots } = await server.ssrLoadModule('/src/api/m3/artifacts.ts')
const { useTaskMonitor } = await server.ssrLoadModule('/src/views/M3/useTaskMonitor.ts')

// 用真实 Vue 生命周期和手动定时器验证竞态，模拟不理会 abort 的传输层。
function mountMonitor(t) {
  const taskId = ref('one'), requests = [], timers = new Set()
  const previous = globalThis.window
  globalThis.window = {
    setTimeout(fn) { timers.add(fn); return fn },
    clearTimeout(fn) { timers.delete(fn) },
  }
  t.mock.method(globalThis, 'fetch', (url, { signal }) => new Promise(resolve => {
    requests.push({ url, signal, respond: (id, status = 200) => resolve(Response.json({ taskId: id }, { status })) })
  }))
  let monitor
  const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {} })
  const app = renderer.createApp({
    setup() {
      monitor = useTaskMonitor(taskId, { reset() {} })
      return () => null
    },
  })
  app.provide(routerKey, {})
  t.after(() => {
    app.unmount()
    if (previous === undefined) delete globalThis.window
    else globalThis.window = previous
  })
  app.mount({})
  return { monitor, taskId, requests, timers }
}

test('手动刷新开始即取消旧定时器，完成后仅重排一次', async t => {
  const { monitor, requests, timers } = mountMonitor(t)
  requests[0].respond('one')
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(timers.size, 1)
  const refresh = monitor.manualRefresh()
  assert.equal(timers.size, 0)
  requests[1].respond('one')
  await refresh
  assert.equal(timers.size, 1)
  assert.equal(requests.length, 2)
})

test('切换任务后忽略迟到的旧响应，拒收与当前任务不符的快照', async t => {
  const { monitor, taskId, requests, timers } = mountMonitor(t)
  taskId.value = 'two'
  await nextTick()
  assert.equal(requests[0].signal.aborted, true)
  requests[0].respond('one')
  requests[1].respond('one')
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(monitor.task.value, null)
  assert.ok(monitor.loadError.value)
  assert.equal(timers.size, 1)
  const refresh = monitor.manualRefresh()
  requests[2].respond('two')
  await refresh
  assert.equal(monitor.task.value.taskId, 'two')
  assert.equal(monitor.loadError.value, '')
})

test('任务在刷新时被删除，清空旧快照且不再轮询', async t => {
  const { monitor, requests, timers } = mountMonitor(t)
  requests[0].respond('one')
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(monitor.task.value.taskId, 'one')
  const refresh = monitor.manualRefresh()
  requests[1].respond('one', 404)
  await refresh
  assert.equal(monitor.task.value, null)
  assert.equal(monitor.notFound.value, true)
  assert.equal(timers.size, 0)
})

function mockPages(t, pages) {
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    const query = new URL(url, 'http://localhost').searchParams
    assert.equal(query.get('kind'), 'SCREENSHOT')
    assert.equal(query.get('limit'), '100')
    calls.push(Number(query.get('afterSeq')))
    assert.ok(pages.length, '不应多拉下一页')
    return Response.json(pages.shift())
  })
  return calls
}
const shot = (seq, artifactKey) => ({ seq, artifactKey, kind: 'SCREENSHOT' })

test('详情截图使用递增游标，保留第一条同序号截图并在游标停滞时退出', async t => {
  const calls = mockPages(t, [
    { items: [shot(4, 'a'), shot(5, 'b')], nextAfterSeq: 0, hasMore: true },
    { items: [shot(5, 'duplicate'), shot(1, 'c')], nextAfterSeq: 5, hasMore: true },
  ])
  const rows = await readScreenshots('run', new AbortController().signal)
  assert.deepEqual(rows.map(i => i.artifactKey), ['c', 'a', 'b'])
  assert.deepEqual(calls, [0, 5])
})

test('审批按截图标识命中即停，已取消的请求不拉取清单', async t => {
  const calls = mockPages(t, [
    { items: [shot(2, 'old')], nextAfterSeq: 7, hasMore: true },
    { items: [shot(8, 'confirm')], nextAfterSeq: 9, hasMore: true },
  ])
  const abort = new AbortController()
  assert.deepEqual(await readScreenshots('run', abort.signal, { key: 'confirm' }), [shot(8, 'confirm')])
  abort.abort()
  assert.deepEqual(await readScreenshots('run', abort.signal), [])
  assert.deepEqual(calls, [0, 7])
})

test('预览跳过视频，保留同序号的多张截图', async t => {
  mockPages(t, [{ items: [shot(3, 'a'), { kind: 'VIDEO', seq: 4 }, shot(3, 'b')], hasMore: false }])
  const rows = await readScreenshots('run', new AbortController().signal, { preview: true })
  assert.deepEqual(rows.map(i => i.artifactKey), ['a', 'b'])
})

const { approvalIdentity, matchesApproval, requiresTakeover, siteHost } = await server.ssrLoadModule('/src/views/M3/approvalContext.ts')

test('仅人工处理的确认请求不允许批准，兼容已有弹窗和普通确认', () => {
  const gate = payload => requiresTakeover({ type: 'confirm.request', payload })
  assert.equal(gate({ question: '是否继续？', manualOnly: true }), true)
  assert.equal(gate({ blockingDialog: { kind: 'confirm' } }), true)
  assert.equal(gate({ question: '我来操作', blockingDialog: null }), false)
  assert.equal(gate({ manualOnly: false }), false)
  for (const invalid of [{ manualOnly: null }, { truncated: true }, { serializeError: true }, { raw: 'bad' }]) {
    assert.equal(gate(invalid), true)
  }
  assert.equal(requiresTakeover(null), false)
})
const { savedResult } = await server.ssrLoadModule('/src/views/M3/resultLayout.ts')
const { isReplayFinalizing } = await server.ssrLoadModule('/src/views/M3/presentation.ts')

test('任务结束后等待正在生成的录像，其他终态由回放页处理', () => {
  assert.equal(isReplayFinalizing({ replayStatus:'RECORDING' }), true)
  assert.equal(isReplayFinalizing({ replayStatus:'READY', recording:{ status:'RECORDING', manifestUrl:'/old' } }), true)
  assert.equal(isReplayFinalizing({ replayStatus:'READY', recording:{ manifestUrl:'  ' } }), true)
  assert.equal(isReplayFinalizing({ replayStatus:'READY', recording:{ manifestUrl:'/recording.json' } }), false)
  for (const replayStatus of ['FAILED','DISABLED','EXPIRED','NO_SESSION']) {
    assert.equal(isReplayFinalizing({ replayStatus }), false)
  }
})
const { timelineBins, buildTimelineMarkers } = await server.ssrLoadModule('/src/views/M4/timeline.ts')

const run = { runId: 'run-a', taskId: 'task-a', controlVersion: 1, pendingConfirmSeq: 9, status: 'WAITING_CONFIRM' }
const event = { runId: run.runId, type: 'confirm.request', seq: 9 }
const capture = (r = run, ev = event, synced = true) => approvalIdentity('project-a', run.taskId, r, ev, synced)

test('an unchanged poll retains a decision, every identity change invalidates it', () => {
  const original = capture()
  assert.ok(matchesApproval(original, capture({ ...run })))
  for (const key of ['projectId', 'taskId', 'runId', 'controlVersion', 'seq']) {
    assert.ok(!matchesApproval(original, { ...original, [key]: 'different' }))
  }
  const next = capture({ ...run, pendingConfirmSeq: 11 }, { ...event, seq: 11 })
  assert.ok(next && !matchesApproval(original, next))
  assert.equal(siteHost('https://username@example.com/path?q=test#hash'), 'example.com')
  assert.equal(siteHost('about:blank'), '未知站点')
})

test('missing or mismatched details, pagination and revoked requests fail closed', () => {
  for (const pendingConfirmSeq of [undefined, null, 10]) assert.equal(capture({ ...run, pendingConfirmSeq }), null)
  for (const status of ['WAITING_HUMAN', 'RUNNING', 'FAILED', 'STOPPED']) assert.equal(capture({ ...run, status }), null)
  assert.equal(capture(run, { ...event, runId: 'other' }), null)
  assert.equal(capture(run, { ...event, type: 'confirm.resolved' }), null)
  assert.equal(capture(run, event, false), null)
  assert.equal(capture(null), null)
})

test('only an explicit flag or the old envelope denotes partial data', () => {
  const wrapper = { truncated: true, originalLength: 8129 }
  assert.equal(savedResult(wrapper).partial, true)
  assert.equal(savedResult({ ...wrapper, preview: 'a' }).preview, 'a')
  assert.equal(savedResult(wrapper, false).partial, false)
  assert.equal(savedResult({ truncated: true }).partial, false)
  assert.equal(savedResult({ ...wrapper, amount: 3 }).partial, false)
  assert.equal(savedResult(null, true).partial, true)
  assert.equal(savedResult({}).summary, '未返回结果')
  assert.equal(savedResult({ note: '未提交' }).summary, '查看执行说明')
})

for (const count of [0, 1, 9, 45, 100]) {
  test('timeline preserves every event and its offset at density ' + count, () => {
    const events = Array.from({ length: count }, (_, i) => ({ seq: i + 1, ts: i * 100 }))
    const markers = buildTimelineMarkers(events, 0, 900)
    for (const target of [32, 44]) for (const timed of [false, true]) {
      const { bins, slots } = timelineBins(markers, 272, target, timed)
      assert.ok(272 / slots >= target)
      assert.deepEqual(bins.flatMap(bin => bin.events), events)
      assert.equal(new Set(bins.map(bin => bin.slot)).size, bins.length)
      assert.ok(bins.every(bin => bin.slot >= 0 && bin.slot < slots))
    }
    assert.deepEqual(markers.map(m => m.offsetMs), events.map(e => e.ts))
  })
}

test('equal timestamps share one group, zero duration uses ordinal buckets', () => {
  const markers = buildTimelineMarkers(Array.from({ length: 45 }, (_, i) => ({ seq: i + 1, ts: 0 })), 0, 900)
  assert.equal(timelineBins(markers, 320, 44, true).bins.length, 1)
  assert.equal(timelineBins(markers, 320, 44, false).bins.length, 7)
})
