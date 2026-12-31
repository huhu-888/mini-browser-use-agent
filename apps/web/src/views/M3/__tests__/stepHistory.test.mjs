import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

const server = await createServer({
  root: fileURLToPath(new URL('../../../..', import.meta.url)),
  configFile: fileURLToPath(new URL('../../../../vite.config.ts', import.meta.url)),
  appType: 'custom',
  logLevel: 'error',
  server: { middlewareMode: true, hmr: false },
})
after(() => server.close())
const { stepHistory } = await server.ssrLoadModule('/src/views/M3/stepHistory.ts')
const event = (seq, type, step = 1) => ({ seq, type, step, runId: 'run-a', ts: seq * 1000 })
const picture = (seq, step = 1) => ({ seq, step, kind: 'SCREENSHOT' })
test('成功后移除没有实际动作的末轮决策，兼容事件乱序与重复 start', () => {
  const events = [event(1, 'agent.action'), event(2, 'agent.observe'), event(4, 'run.step.start', 2),
    event(3, 'run.step.start', 2)]
  const finished = { ...event(5, 'run.finished', null), status: 'SUCCEEDED' }
  assert.deepEqual(stepHistory([finished, ...events]).map(s => s.step), [1])
  assert.equal(stepHistory(events, [], 'SUCCEEDED').length, 1)
  assert.equal(stepHistory([event(1, 'run.step.start'), finished]).length, 0)
  assert.equal(events.length, 4)
})
test('等待中、失败、停止、其他运行及真实动作不被末轮过滤误删', () => {
  const pending = event(1, 'run.step.start')
  for (const status of ['RUNNING', 'WAITING_CONFIRM', 'FAILED', 'STOPPED']) {
    assert.equal(stepHistory([pending], [], status).length, 1)
  }
  assert.equal(stepHistory([pending, { ...event(2, 'run.finished', null), runId: 'b', status: 'SUCCEEDED' }]).length, 1)
  for (const type of ['agent.observe', 'agent.action', 'confirm.request']) {
    assert.equal(stepHistory([pending, event(2, type)], [], 'SUCCEEDED').length, 1)
  }
  assert.equal(stepHistory([pending], [picture(2)], 'SUCCEEDED').length, 1)
})
test('按动作顺序展示，过滤无步号事件和其他运行，不把后续事件当作成功', () => {
  const history = stepHistory([
    event(1, 'run.created', null),
    event(4, 'agent.action', 2),
    event(2, 'agent.action'),
    { ...event(3, 'agent.observe'), runId: 'run-b' },
  ])
  assert.deepEqual(
    history.map((item) => item.step),
    [1, 2],
  )
  assert.equal(history[0].observation, undefined)
})
test('同一步重新发起动作时，不沿用先前的截图和成功观测', () => {
  const [item] = stepHistory(
    [event(2, 'agent.action'), event(3, 'agent.observe'), event(6, 'agent.action')],
    [picture(4)],
  )
  assert.equal(item.start.seq, 6)
  assert.equal(item.shot, undefined)
  assert.equal(item.observation, undefined)
})
test('截图只关联对应步，乱序时优先最新观测和最新截图', () => {
  const [item] = stepHistory(
    [event(3, 'agent.action'), event(7, 'agent.observe'), event(4, 'agent.observe')],
    [picture(7), picture(4), picture(9, 2), { ...picture(8), kind: 'VIDEO' }],
  )
  assert.equal(item.shot.seq, 7)
  assert.equal(item.observation.seq, 7)
})
test('未执行动作时优先展示确认请求，收到动作后显示实际动作', () => {
  const history = [event(1, 'run.step.start'), event(2, 'confirm.request')]
  assert.equal(stepHistory(history)[0].start.seq, 2)
  assert.equal(stepHistory([...history, event(3, 'agent.action')])[0].start.seq, 3)
})
