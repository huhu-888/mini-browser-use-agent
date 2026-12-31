// Manual acceptance test. Live execution creates a local test account, an isolated project
// and three runs using the model configured by the local server.
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { randomBytes } from 'node:crypto'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { setTimeout as wait } from 'node:timers/promises'

const base = 'http://localhost:5173'
const example = 'https://example.com/'
const enabled = process.env.M3_WEEK4_LIVE === '1'
const headers = { 'Content-Type': 'application/json' }

async function api(path, data) {
  const response = await fetch(base + '/api' + path, {
    method: data ? 'POST' : 'GET', headers, body: JSON.stringify(data), signal: AbortSignal.timeout(20000),
  })
  assert.ok(response.ok, path.split('?')[0] + ' HTTP ' + response.status)
  return response.json()
}

async function register() {
  const account = {
    email: 'wk4_' + randomBytes(6).toString('hex') + '@test.local',
    password: randomBytes(22).toString('hex'),
  }
  await api('/auth/register', { ...account, displayName: 'M3 验收' })
  headers.Authorization = 'Bearer ' + (await api('/auth/login', account)).token
  headers['X-Project-Id'] = (await api('/projects', { name: 'M3 Week 4 修复复验' })).id
  return account
}

// Independent Worker session. Only record the test page URL, title and H1, never the image payload.
async function observe(url) {
  const root = 'http://127.0.0.1:8081/internal/sessions'
  const sessionId = crypto.randomUUID()
  const endpoint = root + '/' + sessionId
  const post = (target, body) => fetch(target, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body), signal: AbortSignal.timeout(40000),
  })
  const created = await post(root, { sessionId })
  assert.equal(created.status, 201)
  try {
    let nav = await post(endpoint + '/navigate', { url })
    if (nav.status === 503) nav = await post(endpoint + '/navigate', { url })
    assert.ok(nav.ok, 'Worker navigation ' + url + ' HTTP ' + nav.status)
    const result = await (await fetch(endpoint + '/observation', { signal: AbortSignal.timeout(15000) })).json()
    assert.equal(result.url, url)
    assert.equal(typeof result.mainHeading, 'string')
    return { docLabel: result.title, headingText: result.mainHeading, landingAddress: result.url }
  } finally {
    await fetch(endpoint, { method: 'DELETE', signal: AbortSignal.timeout(15000) })
  }
}

async function download(page, target) {
  const [file] = await Promise.all([page.waitForEvent('download'), target.click()])
  const bytes = readFileSync(await file.path())
  return { name: file.suggestedFilename(), bytes }
}

test('M3 real browser | case, field grounding, JSON export and finished timeline', {
  skip: !enabled, timeout: 480000,
}, async () => {
  const { chromium } = createRequire(import.meta.url)('playwright-core')
  const dir = resolve(process.env.M3_WEEK4_OUT || '../output/m3-week4-results',
    'live-' + new Date().toISOString().slice(0, 19).replaceAll(':', '-'))
  mkdirSync(dir, { recursive: true })
  console.log('Evidence', dir)
  const evidence = { startedAt: new Date().toISOString(), runs: [] }
  const save = () => writeFileSync(join(dir, 'evidence.json'), JSON.stringify(evidence, null, 2) + '\n')
  const browser = await chromium.launch({
    headless: true, executablePath: process.env.CHROME_PATH ||
      (process.platform === 'win32' ? 'C:/Program Files/Google/Chrome/Application/chrome.exe' : undefined),
    ignoreDefaultArgs: ['--headless=old'], args: ['--headless=new'],
  })
  const page = await browser.newPage({ viewport: { width: 1536, height: 1000 }, locale: 'zh-CN' })
  page.setDefaultTimeout(15000)
  const shot = (name, selector) => page.locator(selector).first().screenshot({
    path: join(dir, name + '.png'), animations: 'disabled',
  })
  // Fixed HTML controls site drift. Real Docker Worker, browser, model and persistence throughout.
  const fixture = createServer((_req, res) => {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' })
    res.end('<!doctype html><title>Garden Guide</title><header><h1>Garden Club</h1></header>' +
      '<main><h1 hidden>Invisible</h1><h1>Spring Calendar</h1><p>Planting time.</p></main>')
  })
  try {
    fixture.listen(0, '127.0.0.1')
    await once(fixture, 'listening')
    const host = process.env.M3_LOCAL_WORKER === '1' ? '127.0.0.1' : 'host.docker.internal'
    const control = 'http://' + host + ':' + fixture.address().port + '/'
    const missing = await observe(example)
    const present = await observe(control)
    evidence.observations = { missing, present }
    save()
    // Guard against site changes and a broken probe returning empty strings everywhere.
    assert.equal(missing.headingText, '')
    assert.equal(missing.docLabel, 'Example Domain')
    assert.equal(present.headingText, 'Spring Calendar')
    assert.equal(present.docLabel, 'Garden Guide')
    const account = await register()
    await page.goto(base + '/login')
    await page.locator('input[autocomplete=username]').fill(account.email)
    await page.locator('input[type=password]').fill(account.password)
    await page.locator('button.submit').click()
    const row = page.locator('.case-row').filter({ hasText: '读取网页标题' })
    await row.waitFor()
    const started = Date.now()
    await row.locator('.adjust-case').click()
    await row.locator('.param-control').click()
    await page.getByRole('option', { name: '正文主标题' }).click()
    const preview = row.locator('.goal-preview').filter({ hasText: '正文主标题' })
    const goal = await preview.innerText()
    await row.getByRole('button', { name: '使用此案例' }).click()
    const goalBox = page.locator('#m3-create-goal textarea')
    const urlBox = page.locator('#m3-create-url')
    await page.locator('.case-param-form').waitFor()
    assert.equal(await goalBox.inputValue(), goal)
    assert.ok(new URL(page.url()).searchParams.has('caseId'))
    for (const [name, expected] of [['case', missing], ['fields', missing], ['heading', present]]) {
      const url = expected.landingAddress
      const item = { name, states: [] }
      evidence.runs.push(item)
      if (name !== 'case') {
        await page.goto(base + '/tasks/new')
        await urlBox.fill(url)
        await goalBox.fill('打开 ' + url + ' 并读取页面，最终结果只返回三个顶层字符串字段，键名严格为 docLabel（页面标题）、headingText（正文主标题）、landingAddress（浏览器最终完整网址），不得增加或改名。')
        await page.locator('#m3-create-title').fill(name === 'fields' ? '指定字段 · 无正文主标题' : '指定字段 · 有正文主标题')
      }
      assert.equal(await urlBox.inputValue(), url)
      item.goal = await goalBox.inputValue()
      await shot(name + '-form', '.form-card')
      const response = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/runs')
      await page.getByRole('button', { name: '提交任务' }).click()
      const ack = await response
      assert.equal(ack.status(), 202)
      const { runId } = await ack.json()
      assert.match(runId, /^[a-f0-9-]{36}$/i)
      item.runId = runId
      console.log('Started', name, runId)
      save()
      const path = '/runs/' + runId
      await page.locator('.task-detail-page').waitFor()
      const deadline = Date.now() + 120000
      const frame = page.locator('.frame-viewer img.frame-image').first()
      let run
      do {
        run = await api(path)
        if (!item.states.includes(run.status)) item.states.push(run.status)
        if (!['CREATED', 'QUEUED', 'RUNNING'].includes(run.status)) break
        if (item.live !== '实时' && await frame.isVisible() && await frame.evaluate(img => img.naturalWidth > 0).catch(() => false)) {
          item.live = await page.locator('.frame-viewer .frame-state').first().innerText()
          await shot(name + '-live', '.task-detail-page')
        }
        await wait(350)
      } while (Date.now() < deadline)
      if (!['SUCCEEDED', 'FAILED', 'STOPPED'].includes(run.status)) {
        await api(path + '/stop', { reason: 'user' })
      }
      Object.assign(item, { status: run.status, code: run.errorCode, steps: run.stepsUsed,
        durationMs: run.durationMs, tokens: run.tokensUsed, screenshots: run.evidenceScreenshots?.length })
      const { items } = await api(path + '/events')
      item.events = items.map(({ seq, type, step, action, status }) => ({ seq, type, step, action, status }))
      save()
      assert.equal(run.status, 'SUCCEEDED')
      await page.locator('.result-panel').waitFor()
      if (name === 'case') evidence.firstPanelMs = Date.now() - started
      await page.locator('.result-json summary').click()
      await page.waitForFunction(n => document.querySelectorAll('#run-inspector .step-row').length >= n, item.steps)
      item.timeline = await page.locator('#run-inspector .step-row strong').allTextContents()
      item.displayed = JSON.parse(await page.locator('.result-json pre').innerText())
      const file = await download(page, page.getByRole('button', { name: '导出 JSON' }))
      item.exportName = file.name
      item.exportBytes = file.bytes.length
      item.exported = JSON.parse(file.bytes.toString('utf8'))
      item.exportMatches = JSON.stringify(item.exported) === JSON.stringify(run.result)
      writeFileSync(join(dir, name + '-result.json'), file.bytes)
      await page.waitForFunction(n => {
        const images = [...document.querySelectorAll('.result-panel img.shot-img')]
        return images.length === n && images.every(img => img.complete && img.naturalWidth > 0)
      }, item.screenshots)
      item.loaded = await page.locator('.result-panel img.shot-img').count()
      const screenshot = await download(page, page.locator('.result-panel .shot-download').first())
      item.jpeg = screenshot.bytes.readUInt16BE(0) === 0xffd8
      // 下载截图会向下滚动。回到详情顶部并直接取视口，防止长元素截图把吸顶栏拼到结果中间。
      await page.locator('.task-detail-page').evaluate(el => el.scrollIntoView({ block: 'start', behavior: 'instant' }))
      await page.screenshot({ path: join(dir, name + '-detail.png'), animations: 'disabled' })
      await page.setViewportSize({ width: 390, height: 844 })
      const button = page.getByRole('button', { name: '导出 JSON' })
      await button.scrollIntoViewIfNeeded()
      const rect = await button.boundingBox()
      item.mobileExportVisible = !!rect && rect.x >= 0 && rect.x + rect.width <= 390
      await shot(name + '-mobile', '.result-panel .result-block')
      await page.setViewportSize({ width: 1536, height: 1000 })
      save()
      for (let i = 0; i < 12; i++) {
        const replay = await api(path + '/replay')
        item.replay = replay.replayStatus
        item.frames = replay.recording?.frameCount
        if (item.replay === 'READY' && replay.recording?.status !== 'RECORDING') break
        await wait(500)
      }
      if (item.replay === 'READY') {
        await page.locator('.replay-button').click()
        await page.waitForURL(/\/replay/)
        await page.waitForFunction(() => [...document.images].some(img => img.complete && img.naturalWidth > 300))
        item.replayOpened = true
      }
      save()
      console.log('Finished', name, run.status, item.steps, item.timeline.length, item.exportName)
    }
    verifyResults(evidence, dir)
    evidence.passed = true
  } finally {
    evidence.finishedAt = new Date().toISOString()
    save()
    fixture.close()
    await browser.close()
  }
})

// 可重复检查原始下载文件。修订验收断言时无需再次调用模型或改写原始记录。
function verifyResults(evidence, dir) {
  const { missing, present } = evidence.observations
  assert.deepEqual(evidence.runs.map(item => item.name), ['case', 'fields', 'heading'])
  assert.equal(missing.headingText, '')
  assert.equal(missing.docLabel, 'Example Domain')
  assert.equal(present.headingText, 'Spring Calendar')
  assert.equal(present.docLabel, 'Garden Guide')
  for (const item of evidence.runs) {
    assert.equal(item.status, 'SUCCEEDED')
    assert.equal(item.live, '实时')
    assert.equal(item.exportName, 'result-' + item.runId + '.json')
    assert.equal(item.exportMatches, true)
    assert.deepEqual(item.displayed, item.exported)
    const bytes = readFileSync(join(dir, item.name + '-result.json'))
    assert.equal(bytes.length, item.exportBytes)
    assert.deepEqual(JSON.parse(bytes.toString('utf8')), item.exported)
    if (item.name === 'case') {
      // 案例没有限定全部键名，允许单独返回 pageTitle，但不能将其复制到主标题。
      const headings = Object.entries(item.exported).filter(([key]) =>
        ['mainHeading', 'mainTitle', 'headingText', 'heading', 'h1', '正文主标题', '一级标题'].includes(key))
      assert.ok(headings.length > 0)
      for (const [, value] of headings) assert.equal(value, missing.headingText)
      assert.ok(Object.values(item.exported).includes(example))
    } else {
      assert.deepEqual(item.exported, item.name === 'fields' ? missing : present)
    }
    assert.equal(item.timeline.length, item.steps)
    assert.equal(item.timeline.includes('步骤开始'), false)
    assert.equal(item.jpeg, true)
    assert.ok(item.loaded > 0 && item.loaded === item.screenshots)
    assert.ok(item.replayOpened && item.frames > 0)
    assert.ok(item.mobileExportVisible)
  }
}

const savedDir = process.env.M3_WEEK4_EVIDENCE
if (savedDir) {
  test('M3 stored runs | validate results against original downloads', () => {
    verifyResults(JSON.parse(readFileSync(join(savedDir, 'evidence.json'), 'utf8')), savedDir)
  })
}
