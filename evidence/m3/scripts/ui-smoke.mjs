// 由 replay-smoke.mjs --ui 调用。浏览器只打开本次启动的本地应用。
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'

const require = createRequire(import.meta.url)

// WebSocket 的第一帧可能还是 about:blank。测试页左上角固定有深色标题，
// 除了验证图片被解码，也要等到该区域实际绘制出内容。
function hasPaintedTitle(selector) {
  const img = document.querySelector(selector)
  if (!img?.complete || !img.naturalWidth) return false
  const ctx = document.createElement('canvas').getContext('2d')
  ctx.drawImage(img, 0, 0)
  const pixels = ctx.getImageData(0, 0, 260, 80).data
  let dark = 0
  for (let i = 0; i < pixels.length; i += 4) {
    if (pixels[i + 3] === 255 && pixels[i] < 100 && ++dark > 100) return true
  }
  return false
}

// 两种入口都必须真正把点击和按键送到远端页面，由归还后的 Agent 从观察中读回输入值。
async function testHandoff(ui, sample, request, prepare, capture, folder) {
  const checks = []
  const rounds = Number(process.env.M3_HANDOFF_ROUNDS || 1)
  assert.ok(Number.isInteger(rounds) && rounds >= 1 && rounds <= 50, 'M3_HANDOFF_ROUNDS must be 1..50')
  let windowStart = performance.now()
  for (let i = 0; i < rounds * 2; i++) {
    // 每条脚本约 4 次模型请求。批测按每分钟至多 4 条，避免触发默认的模型配额。
    if (i > 0 && i % 4 === 0) {
      await new Promise(resolve => setTimeout(resolve, Math.max(0, 61000 - (performance.now() - windowStart))))
      windowStart = performance.now()
    }
    const mode = i % 2 === 0 ? 'running' : 'confirmation'
    await writeFile(resolve(folder, 'handoff-progress.json'),
      JSON.stringify({ planned: rounds * 2, next: i + 1, mode, completed: checks }, null, 2))
    const state = prepare(mode)
    const { taskId, runId } = await request('/runs', { startUrl: sample, goal: '人工输入后读取标题' }, 202)
    const path = '/runs/' + runId
    await ui.goto(new URL('/tasks/' + taskId, ui.url()).href)
    if (mode === 'running') {
      for (let i = 0; i < 900 && !state.deciding; i++) await new Promise(r => setTimeout(r, 100))
      assert.ok(state.deciding, 'did not reach model decision')
    } else {
      // 当前顶栏 ControlBar 的确认入口在 .control-actions；旧布局在 .banner-actions，按按钮角色匹配两者。
      await ui.getByRole('button', { name: '去确认', exact: true }).click({ timeout: 90000 })
    }
    // 当前顶栏按钮文案为“接管浏览器”，旧版为“接管”，两者都指向同一个 POST /takeover 入口。
    const takeoverButton = mode === 'running'
      ? ui.getByRole('button', { name: /^接管(?:浏览器)?$/ })
      : ui.getByRole('button', { name: '我来操作', exact: true })
    const canvas = ui.locator('.session-stage canvas.is-interactive')
    // t0 统一为 running 的“接管”或 confirmation 的“我来操作”点击之前；所有时间在同一 Node 进程用 performance.now() 取单调时钟。
    let takeoverHttpAt = null
    const takeoverResponse = ui.waitForResponse(r =>
      r.request().method() === 'POST' && new URL(r.url()).pathname.endsWith('/takeover'), { timeout: 30000 })
      .then(r => {
        takeoverHttpAt = performance.now()
        return r
      })
    takeoverResponse.catch(() => {}) // 点击失败时避免等待响应的 Promise 变成未处理拒绝；下面仍 await 原始 Promise。
    const measuredAt = new Date().toISOString()
    const takeoverStartedAt = performance.now()
    await takeoverButton.click()
    const takeoverHttpStatus = (await takeoverResponse).status()
    const clickToHttpMs = Math.round(takeoverHttpAt - takeoverStartedAt)
    await canvas.waitFor()
    const clickToOperableMs = Math.round(performance.now() - takeoverStartedAt)
    assert.equal(await ui.locator('.frame-viewer, .session-stage button:has-text("交还控制")').count(), 0)
    const taken = await request(path)
    assert.equal(taken.status, 'WAITING_HUMAN')
    if (process.argv.includes('--privacy')) {
      const obs = await request('/sessions/' + taken.sessionId + '/observation')
      if (mode === 'running') {
        assert.ok(obs.nodes.some(n => n.role === 'password' && n.value == null))
      } else {
        assert.ok(!obs.nodes.some(n => n.role === 'password'))
        assert.ok(obs.nodes.some(n => n.name === 'Code' && n.value == null))
      }
      assert.ok(obs.nodes.some(n => n.value === 'PUBLIC_TEXT'))
      assert.ok(!/FIELD_SECRET|CODE_SECRET/.test(JSON.stringify(obs)))
    }
    const box = await canvas.boundingBox()
    await canvas.click({ position: { x: box.width * 170 / 1280, y: box.height * 190 / 720 } })
    const typingStartedAt = performance.now()
    await ui.keyboard.type(state.marker, { delay: 90 })
    for (let i = 0; i < 100 && !state.typed; i++) await new Promise(r => setTimeout(r, 100))
    assert.ok(state.typed, 'remote page did not receive keyboard input')
    for (let i = 0; i < 20 && typeof state.firstInputAckAt !== 'number'; i++) await new Promise(r => setTimeout(r, 50))
    assert.equal(typeof state.firstInputAckAt, 'number', 'fixture did not receive first input signal')
    const clickToFirstInputAckMs = Math.round(state.firstInputAckAt - takeoverStartedAt)
    const typingToFirstInputAckMs = Math.round(state.firstInputAckAt - typingStartedAt)
    await ui.waitForTimeout(800) // 等远端最后一次输入对应的帧到达再截图
    await capture('handoff-' + mode + (rounds === 1 ? '' : '-' + (Math.floor(i / 2) + 1)))
    const returnStartedAt = performance.now()
    await ui.getByRole('button', { name: '归还控制', exact: true }).click()
    await ui.locator('.session-stage').waitFor({ state: 'detached' })
    const returnClickToSessionDetachedMs = Math.round(performance.now() - returnStartedAt)
    state.release()
    const result = ui.locator('.result-pre')
    await result.waitFor({ state: 'attached', timeout: 30000 })
    if (!await result.isVisible()) await ui.locator('details.result-json summary').click()
    assert.ok((await result.innerText()).includes(state.marker))
    const finished = await request(path)
    assert.equal(finished.status, 'SUCCEEDED')
    assert.equal(finished.controlVersion, taken.controlVersion + 1)
    assert.equal(finished.result.title, state.marker)
    const { items } = await request(path + '/events')
    assert.deepEqual(items.filter(e => e.type.startsWith('human.')).map(e => e.type),
      ['human.takeover', 'human.return'])
    if (process.argv.includes('--privacy')) {
      assert.deepEqual(finished.result.items, [{ accessToken: '***', count: 3 }])
      assert.ok(!/BODY_SAMPLE|RESULT_SAMPLE/.test(JSON.stringify(items)))
      assert.deepEqual(JSON.parse(await result.innerText()), finished.result)
      const [file] = await Promise.all([
        ui.waitForEvent('download'),
        ui.getByRole('button', { name: '导出 JSON' }).click(),
      ])
      assert.equal(file.suggestedFilename(), 'result-' + runId + '.json')
      assert.deepEqual(JSON.parse(await readFile(await file.path(), 'utf8')), finished.result)
    }
    checks.push({ mode, runId, status: finished.status, inputReceived: state.typed, reread: true,
      ...(process.argv.includes('--privacy') ? { redactedExportMatchesResponse: true } : {}),
      versions: [taken.controlVersion, finished.controlVersion], screenshots: finished.evidenceScreenshots.length,
      timings: { mode, measuredAt, clickToHttpMs, takeoverHttpStatus, clickToOperableMs,
        clickToFirstInputAckMs, typingToFirstInputAckMs, returnClickToSessionDetachedMs } })
  }
  await writeFile(resolve(folder, 'handoff-progress.json'),
    JSON.stringify({ planned: rounds * 2, completed: checks }, null, 2))
  return checks
}

function summarizeHandoffs(checks) {
  const ms = checks.map(c => c.timings.clickToOperableMs).sort((a,b) => a-b)
  const quantile = p => ms[Math.ceil(ms.length * p) - 1]
  return { count:checks.length, succeeded:checks.filter(c => c.status === 'SUCCEEDED').length,
    overTwoSeconds:ms.filter(n => n > 2000).length, p50Ms:quantile(0.50), p95Ms:quantile(0.95), maxMs:ms.at(-1) }
}

export async function testUi({ base, webPort, account, sample, expectedTitle, goal, request, prepareApproval, prepareHandoff }) {
  const { chromium } = require('playwright-core')
  const root = resolve('apps/web')
  const vite = dirname(createRequire(resolve(root, 'package.json')).resolve('vite/package.json'))
  const { preview } = await import(pathToFileURL(resolve(vite, 'dist/node/index.js')))
  const web = await preview({
    root, configFile: false, logLevel: 'error',
    build: { outDir: process.env.M3_UI_DIST ? resolve(process.env.M3_UI_DIST) : 'dist' },
    preview: { host: '127.0.0.1', port: webPort, strictPort: true, proxy: {
      '/api': { target: base, changeOrigin: true },
      '/ws': { target: base.replace(/^http/, 'ws'), ws: true, changeOrigin: true }
    } }
  })
  const folder = resolve(process.env.M3_UI_OUTPUT || 'apps/server/target/m3-ui-smoke')
  let browser
  const failedRequests = []
  try {
    await mkdir(folder, { recursive: true })
    browser = await chromium.launch({ headless: true, executablePath: process.env.M3_UI_BROWSER })
    const ui = await browser.newPage({ viewport: { width: 1536, height: 1050 }, locale: 'zh-CN' })
    const capture = async name => ui.screenshot({ path: resolve(folder, name + '.png'), fullPage: true })
    ui.setDefaultTimeout(20000)
    ui.on('response', r => {
      if (r.status() >= 400) failedRequests.push([new URL(r.url()).pathname, r.status()])
    })
    ui.on('pageerror', e => failedRequests.push(['pageerror', e.name]))
    await ui.goto('http://127.0.0.1:' + webPort + '/login')
    await ui.locator('input[autocomplete=username]').fill(account.email)
    await ui.locator('input[type=password]').fill(account.password)
    await ui.locator('button.submit').click()
    await ui.locator('.case-card').nth(4).waitFor()
    if (prepareHandoff) {
      const handoffs = await testHandoff(ui, sample, request, prepareHandoff, capture, folder)
      assert.deepEqual(failedRequests, [])
      return { handoffs, handoffSummary: summarizeHandoffs(handoffs) }
    }
    assert.equal(await ui.locator('.case-card').count(), 5)
    await capture('home')
    await ui.locator('.case-card').filter({ hasText: '读取网页标题' }).click()
    const url = ui.locator('#m3-create-url')
    await ui.locator('.case-param-form').waitFor()
    assert.equal(await url.inputValue(), 'https://example.com/')
    assert.equal(await ui.locator('#m3-create-goal textarea').inputValue(), goal)
    await url.fill(sample)
    const accepted = ui.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/api/runs'))
    await ui.getByRole('button', { name: '提交任务' }).click()
    const response = await accepted
    assert.equal(response.status(), 202)
    const { runId, taskId } = await response.json()
    const path = '/runs/' + runId
    await ui.locator('.task-detail-page').waitFor()
    assert.ok(ui.url().includes('/tasks/' + taskId))
    await ui.waitForFunction(hasPaintedTitle, 'img.frame-image', { timeout: 90000 })
    await ui.locator('.frame-viewer').screenshot({ path: resolve(folder, 'live.png') })
    await ui.waitForFunction(() => {
      const shots = [...document.querySelectorAll('.result-panel img.shot-img')]
      return shots.length === 3 && shots.every(img => img.complete && img.naturalWidth > 0)
    }, undefined, { timeout: 30000 })
    assert.ok((await ui.locator('.result-pre').textContent()).includes(expectedTitle))
    await ui.locator('.result-panel').screenshot({ path: resolve(folder, 'evidence.png') })
    const { items: events } = await request(path + '/events')
    const actions = events.filter(e => e.type === 'agent.action')
    assert.deepEqual(actions.map(e => e.action), ['navigate', 'wait', 'extract'])
    const observations = events.filter(e => e.type === 'agent.observe')
      .map(e => ({ action: e.action, ok: e.payload?.ok, errorCode: e.errorCode }))
    assert.equal(observations.length, actions.length)
    assert.ok(observations.every(e => e.ok), JSON.stringify(observations))
    assert.equal(events.at(-1).type, 'run.finished')
    const run = await request(path)
    assert.equal(run.status, 'SUCCEEDED')
    // 任务终态和 M2 录像清单分别提交。仅在录制仍在进行时等待，失败状态立即暴露。
    let replay = await request(path + '/replay')
    let finalizationPolls = 0
    while (finalizationPolls < 30 && (replay.replayStatus === 'RECORDING'
      || (replay.replayStatus === 'READY' && replay.recording?.status === 'RECORDING'))) {
      await new Promise(resolve => setTimeout(resolve, 200))
      replay = await request(path + '/replay')
      finalizationPolls++
    }
    assert.equal(replay.replayStatus, 'READY')
    assert.notEqual(replay.recording?.status, 'RECORDING')
    await ui.setViewportSize({ width: 1980, height: 1110 })
    // 首次查询模拟任务已结束、录像仍在收尾。后续查询必须使用本轮真实清单。
    let replayChecks = 0
    const replayPath = '/api' + path + '/replay'
    if (process.argv.includes('--pending-replay')) {
      await ui.route('**' + replayPath, async route => {
        replayChecks++
        if (replayChecks === 1) {
          await route.fulfill({ json: { ...replay, replayStatus: 'RECORDING',
            recording: { ...replay.recording, status: 'RECORDING', manifestUrl: null } } })
        } else {
          await route.continue()
        }
      })
    }
    await ui.getByRole('button', { name: '查看回放' }).click()
    await ui.locator('.event-row').first().waitFor()
    if (process.argv.includes('--pending-replay')) {
      assert.ok(replayChecks >= 3, 'M3 应在清单就绪后再进入 M4')
    }
    const { items: frames } = await request('/sessions/' + run.sessionId + '/recording/frames')
    const jumps = []
    for (const action of actions) {
      const offset = action.ts - replay.recording.startedAt
      const index = frames.findLastIndex(f => f.offsetMs <= offset)
      assert.ok(index >= 0)
      const label = '#' + action.seq
      await ui.locator('.event-row').getByText(label, { exact: true }).click()
      await ui.waitForFunction(({ label, pos }) => {
        const frame = document.querySelector('.frame-card img')
        return document.querySelector('.event-row.selected .seq')?.textContent === label &&
          document.querySelector('.frame-card .el-tag')?.textContent.trim() === pos &&
          frame?.complete && frame.naturalWidth > 0
      }, { label, pos: (index + 1) + ' / ' + frames.length })
      const gapMs = offset - frames[index].offsetMs
      assert.ok(gapMs <= 1000)
      jumps.push({ seq: action.seq, action: action.action, displayedFrame: index + 1, gapMs })
    }
    const replayShots = events.filter(e => e.type === 'artifact.screenshot')
    assert.equal(replayShots.length, 3)
    for (const shot of replayShots) {
      const label = '#' + shot.seq
      await ui.locator('.event-row').getByText(label, { exact: true }).click()
      await ui.locator('.detail-card .el-tag').filter({ hasText: label }).waitFor()
      await ui.waitForFunction(hasPaintedTitle, '.detail-card .evidence-image img')
    }
    // 使用真实视口核对侧栏与返回链接。整页拼图可能在固定侧栏过渡期间重新排版。
    await ui.locator('.detail-card').screenshot({ path: resolve(folder, 'replay-detail.png') })
    await ui.evaluate(() => window.scrollTo({ top: 0, behavior: 'instant' }))
    const replayLayout = []
    for (const expanded of [true, false, true]) {
      const toggle = ui.locator('.workspace-sidebar .sidebar-toggle')
      if (replayLayout.length) await toggle.click()
      assert.equal(await toggle.getAttribute('aria-expanded'), String(expanded))
      const layout = await ui.evaluate(async () => {
        const sidebar = document.querySelector('.workspace-sidebar')
        const main = document.querySelector('.console-page')
        await Promise.all([sidebar, main].flatMap(el => el.getAnimations().map(a => a.finished)))
        const link = main.querySelector('.back-link')
        const box = link.getBoundingClientRect()
        const target = document.elementFromPoint(box.left + 3, box.top + box.height / 2)
        return { sidebarRight: sidebar.getBoundingClientRect().right, backLeft: box.left,
          clickable: link.contains(target), width: innerWidth, scrollWidth: document.documentElement.scrollWidth }
      })
      assert.ok(layout.clickable && layout.backLeft >= layout.sidebarRight &&
        layout.scrollWidth <= layout.width + 1, JSON.stringify(layout))
      replayLayout.push({ expanded, ...layout })
    }
    assert.ok(replayLayout[1].sidebarRight < replayLayout[0].sidebarRight)
    assert.equal(replayLayout[2].sidebarRight, replayLayout[0].sidebarRight)
    await ui.screenshot({ path: resolve(folder, 'replay.png'), animations: 'disabled' })
    prepareApproval()
    await ui.setViewportSize({ width: 1536, height: 1050 })
    await ui.goto('http://127.0.0.1:' + webPort + '/')
    const freeGoal = '打开测试页，确认后提取标题'
    await ui.locator('.create-task').waitFor()
    let caseRequests = 0
    const countCases = r => { if (new URL(r.url()).pathname === '/api/cases') caseRequests++ }
    ui.on('request', countCases)
    await ui.locator('.create-task').click()
    await ui.locator('#m3-create-goal textarea').fill(freeGoal)
    assert.equal(await ui.locator('#m3-create-goal textarea').inputValue(), freeGoal)
    ui.off('request', countCases)
    assert.equal(caseRequests, 0)
    await url.fill(sample)
    const manual = ui.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/api/runs'))
    await ui.getByRole('button', { name: '提交任务' }).click()
    const acceptedManual = await manual
    assert.equal(acceptedManual.status(), 202)
    const second = await acceptedManual.json()
    const manualPath = '/runs/' + second.runId
    await ui.getByRole('button', { name: '去确认', exact: true }).click({ timeout: 90000 })
    await ui.waitForFunction(hasPaintedTitle, '.shot-block img.shot-img')
    const pending = await request(manualPath)
    assert.equal(pending.status, 'WAITING_CONFIRM')
    const pendingEvents = await request(manualPath + '/events')
    const confirm = pendingEvents.items.find(e => e.type === 'confirm.request' && e.seq === pending.pendingConfirmSeq)
    assert.ok(confirm, '待确认序号必须指向当前请求')
    assert.match(confirm.screenshotKey, /^snap-/)
    const shot = pendingEvents.items.find(e => e.type === 'artifact.screenshot' && e.screenshotKey === confirm.screenshotKey)
    assert.equal(shot.step, confirm.step)
    assert.ok((await ui.locator('.confirm-side .context').textContent()).includes(shot.screenshotKey))
    await capture('approval')
    await ui.locator('button.decision-btn').filter({ hasText: '批准并继续' }).click()
    const resolved = ui.waitForResponse(r => r.request().method() === 'POST' &&
      r.url().endsWith('/api' + manualPath + '/confirm'))
    const review = ui.getByRole('dialog', { name: '确认本次操作' })
    await review.getByRole('button', { name: '批准并继续' }).click()
    const confirmation = await resolved
    assert.equal(confirmation.status(), 202)
    assert.equal(confirmation.request().postDataJSON().expectedConfirmSeq, confirm.seq)
    assert.equal(confirmation.request().postDataJSON().controlVersion, pending.controlVersion)
    await ui.locator('.task-detail-page').waitFor()
    await ui.locator('.result-pre').waitFor({ state: 'attached' })
    assert.ok((await ui.locator('.result-pre').textContent()).includes(expectedTitle))
    const approved = await request(manualPath)
    assert.equal(approved.status, 'SUCCEEDED')
    const resolvedEvents = await request(manualPath + '/events')
    assert.deepEqual(resolvedEvents.items.filter(e => e.type.startsWith('confirm.')).map(e => e.type),
      ['confirm.request', 'confirm.resolved'])
    assert.deepEqual(failedRequests, [])
    return { taskId, runId, cases: 5, liveImage: true, status: run.status, screenshots: 3,
      replay: replay.replayStatus, frames: frames.length, observations, jumps,
      replayLayout, finalizationPolls, pendingReplayChecks: replayChecks || undefined, freeGoalCaseRequests: caseRequests,
      replayScreenshotSeq: replayShots.map(shot => shot.seq),
      manual: { taskId: second.taskId, runId: second.runId, status: approved.status,
        pending: pending.status, confirmationSeq: confirm.seq, approvalScreenshotSeq: shot.seq,
        screenshots: approved.evidenceScreenshots.length } }
  } catch (e) {
    const ui = browser?.contexts()[0]?.pages()[0]
    if (ui && !ui.url().includes('/login')) {
      await ui.screenshot({ path: resolve(folder, 'failure.png'), fullPage: true }).catch(() => {})
    }
    console.error('UI errors', failedRequests)
    throw e
  } finally {
    await browser?.close()
    web.httpServer.closeAllConnections()
    web.httpServer.close()
  }
}
