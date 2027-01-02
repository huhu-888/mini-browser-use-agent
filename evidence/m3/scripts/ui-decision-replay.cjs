// Run after npm run check. Install playwright-core in a separate tools directory or set NODE_PATH.
// All app requests are intercepted. No running services or user profile are needed.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const { pathToFileURL } = require('node:url')
const fs = require('node:fs')
const path = require('node:path')
const root = path.resolve(__dirname, '../../../apps/web')
const vite = createRequire(path.join(root, 'package.json')).resolve('vite/package.json')
const output = process.env.UI_EVIDENCE
const tid = '00000000-0000-4000-8000-000000000001'
const rid = '00000000-0000-4000-8000-000000000002'
const question = '已经整理好本周需要补货的图书、价格、库存与供应商资料，并按采购清单核对了数量、单价、折扣和配送方式。请确认是否继续提交订单，共计 12,860 元？提交后将无法撤销。'
const code = 'def example(n):\n    if n > 1:\n        return n * 2\n    return n'
const evidence = []
const errors = []

async function verify(browser, base, width, height) {
  const page = await browser.newPage({ viewport: { width, height }, locale: 'zh-CN',
    colorScheme: width <= 390 ? 'dark' : 'light', hasTouch: width <= 390 })
  page.setDefaultTimeout(6500)
  page.on('pageerror', e => errors.push(e.message))
  await page.addInitScript(() => {
    localStorage.setItem('mb.token', 'synthetic')
    localStorage.setItem('mb.projectId', 'fixture')
    Object.defineProperty(navigator, 'clipboard', { value: { writeText: async text => { window.copied = text } } })
  })
  const shot = async name => {
    if (output) await page.screenshot({ path: path.join(output, name + '-' + width + '.png') })
  }
  let count = 9
  let seq = 9
  let version = 1
  let status = 'WAITING_CONFIRM'
  let result = null
  let manualOnly = true
  let eventError = false
  let conflict = false
  let unavailable = false
  let unauthorized = false
  let writes = []
  const now = Date.now() - 17000
  const go = route => page.goto(base + route, { waitUntil: 'load' })
  const button = (name, target = page) => target.getByRole('button', { name, exact: true })
  await page.routeWebSocket(/.*/, socket => socket.close())
  await page.route('**/*', async route => {
    const req = route.request()
    const u = new URL(req.url())
    if (u.origin !== base) return route.abort()
    const url = u.pathname
    if (!url.startsWith('/api/')) return route.continue()
    const run = { runId: rid, taskId: tid, status, controlVersion: version, pendingConfirmSeq: seq,
      failureSeq: status === 'FAILED' ? 4 : null, stepsUsed: 3, maxSteps: 12, createdAt: now,
      evidenceScreenshots: [], tokensUsed: 100, result }
    let json = { items: [], total: 0, hasMore: false }
    if (req.method() !== 'GET') {
      writes.push({ path: url, body: req.postDataJSON() })
      if (unavailable) return route.abort('timedout')
      if (unauthorized) return route.fulfill({ status: 401, json: { code: 'unauthorized' } })
      if (conflict) return route.fulfill({ status: 409, json: { code: 'session-state-conflict' } })
      status = 'RUNNING'
      json = { runId: rid, status }
    } else if (url.endsWith('/auth/me')) json = { id: 1, email: 'demo@example.com' }
    else if (url.endsWith('/projects')) json.items = [{ id: 'fixture', name: '演示项目', role: 'OWNER' }]
    else if (url.endsWith('/tasks/' + tid)) json = { taskId: tid, currentRun: run, title: '核对图书清单',
      startUrl: 'https://example.com/books', goal: '核对价格和库存', createdAt: now, history: [] }
    else if (url.endsWith('/replay')) json = { run, replayStatus: 'DISABLED' }
    else if (url.endsWith('/events')) {
      if (eventError) return route.fulfill({ status: 500, json: { code: 'internal' } })
      const events = Array.from({ length: count }, (_, i) => {
        const n = i + 1
        const asking = status === 'WAITING_CONFIRM'
        const type = !asking ? 'agent.action' : n === 10 ? 'confirm.resolved' :
          n === 9 || n === 11 ? 'confirm.request' : 'run.step.start'
        return { seq: n, runId: rid, step: n, ts: now + i * 100, type, status, actor: 'AGENT',
          action: asking ? undefined : 'navigate', payload: {
            manualOnly, question: manualOnly ? '请接管浏览器核对页面。' : n === 9 ? question : '请核对新的操作 B',
            options: manualOnly ? [] : ['继续', '稍后处理'] } }
      })
      const after = Number(u.searchParams.get('afterSeq'))
      const end = Math.min(count, after + Number(u.searchParams.get('limit') || 500))
      json = { ...json, items: events.slice(after, end), hasMore: end < count,
        runId: rid, nextAfterSeq: end }
    }
    return route.fulfill({ json })
  })

  const approve = page.locator('.decision-approve')
  const dialog = page.locator('dialog.review[open]')
  const approval = '/tasks/' + tid + '/approval'
  await go(approval)
  await page.getByRole('heading', { name: '需要你接管浏览器' }).waitFor()
  await button('我来操作').waitFor()
  assert.equal(await approve.count(), 0)
  assert.equal(await button('批准并继续').count(), 0)
  assert.equal(await button('我来操作').isEnabled(), true)
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true)
  assert.equal(writes.length, 0)
  const titleFits = await page.locator('.run-title h1').evaluate(el => {
    const text = el.querySelector('button') ?? el
    return text.scrollWidth <= text.clientWidth + 1
  })
  assert.ok(titleFits, 'six-character task title is clipped')
  await page.evaluate(() => document.fonts.ready)
  await shot('manual-only')
  evidence.push({ width, manualOnly: true, approvalButtons: 0, takeoverEnabled: true })
  manualOnly = false
  await go(approval)
  await approve.click()
  await dialog.waitFor()
  assert.ok((await dialog.innerText()).includes(question))
  assert.match(await dialog.innerText(), /稍后处理/)
  assert.equal(await page.evaluate(() => document.activeElement.innerText), '再看看')
  await shot('decision')
  await page.keyboard.press('Enter')
  await dialog.waitFor({ state: 'hidden' })
  assert.equal(await approve.evaluate(el => document.activeElement === el), true)
  await approve.click()
  await dialog.waitFor()
  count = seq = 11
  // Same version, different event. Both channels must converge before a new decision.
  await dialog.waitFor({ state: 'hidden' })
  await page.getByText('请核对新的操作 B', { exact: true }).first().waitFor()
  assert.equal(writes.length, 0)
  await shot('superseded')
  await page.locator('.decision-reject').click()
  const reason = page.locator('.reject-editor textarea')
  await reason.fill('仅用于旧请求')
  await page.waitForTimeout(2150)
  assert.equal(await reason.inputValue(), '仅用于旧请求')
  version = 2
  await reason.waitFor({ state: 'hidden' })
  await approve.click()
  eventError = true
  await dialog.waitFor({ state: 'hidden' })
  assert.equal(await approve.isDisabled(), true)
  assert.equal(writes.length, 0)
  eventError = false
  await approve.click()
  conflict = true
  await button('批准并继续', dialog).evaluate(b => { b.click(); b.click() })
  await page.waitForFunction(() => document.querySelector('.approval-alert'))
  assert.equal(writes.length, 1)
  assert.equal(writes[0].path, '/api/runs/' + rid + '/confirm')
  assert.deepEqual(writes[0].body, { decision: 'approve', expectedConfirmSeq: 11, controlVersion: 2 })
  await page.locator('.decision-reject').click()
  assert.equal(await reason.inputValue(), '')
  await reason.fill('请重新核对')
  conflict = false
  await button('确认驳回').click()
  await page.waitForURL(base + '/tasks/' + tid)
  assert.deepEqual(writes[1].body, { decision: 'reject', note: '请重新核对', expectedConfirmSeq: 11, controlVersion: 2 })
  assert.equal(writes.length, 2)
  evidence.push({ width, staleWrites: 0, decisions: writes.map(w => w.body) })

  status = 'FAILED'
  for (count of [0, 1, 9, 45, 100]) {
    await go('/tasks/' + tid + '/replay')
    await page.locator('.timeline-card').waitFor()
    const track = page.locator('.overview-rail')
    if (!count) {
      await page.getByText('暂无事件', { exact: true }).first().waitFor()
      assert.equal(await track.count(), 0)
      continue
    }
    await track.waitFor()
    await track.evaluate(el => el.scrollIntoView({ block: 'center' }))
    await page.waitForTimeout(150)
    const checks = await track.locator('button').evaluateAll(buttons => buttons.map(el => {
      const { x, y, width, height } = el.getBoundingClientRect()
      const hit = dx => el.contains(document.elementFromPoint(x + dx, y + height / 2))
      return { width, count: Number(el.innerText) || 1, ok: [2, width / 2, width - 2].every(hit) }
    }))
    assert.ok(checks.every(c => c.ok && c.width >= (width <= 390 ? 44 : 32) - 0.1), JSON.stringify(checks))
    assert.equal(checks.reduce((sum, c) => sum + c.count, 0), count)
    assert.equal(await page.locator('.event-row').count(), count)
    if (count >= 45) {
      await shot('timeline-' + count)
      const markers = track.locator('button')
      await markers.first().focus()
      await page.keyboard.press('ArrowRight')
      await page.keyboard.press('Enter')
      const picker = page.locator('.event-picker')
      await picker.waitFor()
      await page.keyboard.press('Escape')
      await picker.waitFor({ state: 'hidden' })
      assert.ok(await markers.nth(1).evaluate(el => el === document.activeElement))
      await markers.last().click()
      await picker.locator('button').last().click()
      assert.equal(await page.locator('.event-row.selected .seq').innerText(), '#' + count)
      await button('定位失败 #4').click()
      assert.equal(await page.locator('.event-row.selected .seq').innerText(), '#4')
    }
    evidence.push({ width, count, targets: checks.length, misses: 0 })
  }

  status = 'RUNNING'
  count = 403
  await go('/tasks/' + tid)
  await page.getByRole('tab', { name: '诊断' }).click()
  const timeline = page.locator('.event-timeline')
  const diagnosticRows = timeline.locator('.timeline-item')
  const checkWindow = async (first, last) => {
    await timeline.getByText('#' + first, { exact: true }).waitFor()
    assert.equal(await diagnosticRows.count(), first - last + 1)
    assert.equal(await diagnosticRows.first().locator('.timeline-seq').innerText(), '#' + first)
    assert.equal(await diagnosticRows.last().locator('.timeline-seq').innerText(), '#' + last)
  }
  await checkWindow(403, 304)
  if (width <= 390) {
    const heading = page.locator('.run-title h1')
    assert.ok(await heading.evaluate(el => el.clientWidth >= 120), 'task title must have room on mobile')
  }
  assert.equal(await timeline.locator('pre').count(), 0)
  await diagnosticRows.first().locator('summary').click()
  await diagnosticRows.first().locator('pre').waitFor()
  assert.equal(await timeline.locator('pre').count(), 1)
  await button('更早', timeline).click()
  await checkWindow(303, 204)
  count = 408
  await timeline.getByText('408', { exact: true }).waitFor()
  await checkWindow(303, 204)
  await shot('diagnostics-history')
  for (const first of [203, 103, 3]) {
    await button('更早', timeline).click()
    await checkWindow(first, Math.max(1, first - 99))
  }
  assert.equal(await button('更早', timeline).isDisabled(), true)
  await button('较新', timeline).click()
  await checkWindow(103, 4)
  await button('回到最新', timeline).click()
  await checkWindow(408, 309)
  assert.ok(await timeline.evaluate(el => el.scrollWidth <= el.clientWidth + 1))
  evidence.push({ width, diagnostics: count, mounted: await diagnosticRows.count(), anchored: true })

  status = 'SUCCEEDED'
  count = 9
  result = { truncated: true, originalLength: 8219, preview: '这是一段已保存的结果预览。' }
  await go('/tasks/' + tid)
  await page.getByText('仅保留部分结果', { exact: true }).first().waitFor()
  assert.doesNotMatch(await page.locator('main').innerText(), /查看完整结果|任务已成功/)
  await shot('partial')
  result = { python_code: code, note: '未能提交到站点，以下为参考答案。' }
  await go('/tasks/' + tid)
  await page.locator('.snippet button').last().click()
  await page.waitForFunction(() => window.copied)
  assert.equal(await page.evaluate(() => window.copied), code)
  assert.equal(await page.locator('.answer table').count(), 0)

  // 对照任务详情中的分页结果，验证表格、单页原文和完整导出各自的数据范围。
  const titles = ['A Light in the ...', 'Tipping the Velvet', 'Soumission', 'Sharp Objects',
    'Sapiens: A Brief History ...', 'The Requiem Red', 'The Dirty Little Secrets ...', 'The Coming Woman: A ...']
  const prices = ['£51.77', '£53.74', '£50.10', '£47.82', '£54.23', '£22.65', '£33.34', '£17.93']
  result = {
    note: '已达 30 步上限。仅第 1 页的 20 本图书书名与价格在本轮观测中可见并已如实收录；第 2、3 页的数据未能在最终输出时保留或核对。书名按列表页原样保留（含页面截断的省略号）。',
    page1: Array.from({ length: 20 }, (_, i) => ({ title: titles[i] ?? 'Sample ' + (i + 1), price: prices[i] ?? '£9.00' })),
    page2: [], page3: null,
  }
  count = 3
  await go('/tasks/' + tid)
  const records = page.locator('.records')
  const rows = records.locator('tbody tr')
  await rows.first().waitFor()
  assert.equal(await rows.count(), 8)
  assert.deepEqual(await records.locator('th').allTextContents(), ['#', '书名', '价格'])
  assert.equal(await rows.nth(2).locator('.numeric').innerText(), '£50.10')
  const fits = () => records.evaluate(el => el.scrollWidth <= el.clientWidth + 1 &&
    document.documentElement.scrollWidth <= innerWidth + 1)
  assert.ok(await fits())
  assert.ok(await page.locator('.run-title h1').evaluate(el => el.scrollWidth <= el.clientWidth + 1))
  await shot('books')
  await button('展开其余 12 条', records).click()
  assert.equal(await rows.count(), 20)
  await records.getByRole('button', { name: /第 2 页/ }).click()
  await records.getByText('第 2 页没有返回记录').waitFor()
  await records.getByRole('button', { name: /第 1 页/ }).click()
  assert.equal(await rows.count(), 8)
  await button('JSON', records).click()
  assert.ok(await fits())
  assert.deepEqual(JSON.parse(await records.locator('pre').innerText()), result.page1)
  assert.equal(await records.locator('pre').textContent(), JSON.stringify(result.page1, null, 2))
  await button('代码自动换行', records).click()
  assert.equal(await records.locator('pre').evaluate(el => getComputedStyle(el).whiteSpace), 'pre')
  await button('代码自动换行', records).click()
  await button('复制', records).click()
  await button('已复制', records).waitFor()
  assert.deepEqual(JSON.parse(await page.evaluate(() => window.copied)), result.page1)
  await button('表格', records).click()
  if (output) {
    // 截取完整结果区，避免预览图被页面吸顶栏遮挡。
    await page.setViewportSize({ width, height: 1360 })
    await page.evaluate(() => window.scrollTo(0, 0))
    const panel = page.locator('.result-wrap')
    await panel.screenshot({ path: path.join(output, 'table-' + width + '.png') })
    await button('JSON', records).click()
    await panel.screenshot({ path: path.join(output, 'source-' + width + '.png') })
    await button('表格', records).click()
    await page.setViewportSize({ width, height })
  }
  await page.locator('.result-json summary').click()
  assert.deepEqual(JSON.parse(await page.locator('.result-pre').innerText()), result)
  const [download] = await Promise.all([page.waitForEvent('download'), button('导出 JSON').click()])
  assert.deepEqual(JSON.parse(fs.readFileSync(await download.path(), 'utf8')), result)
  evidence.push({ width, resultRecords: 20, emptyPage: true, copyMatches: true, exportMatches: true })

  // A changed project, a transport failure or a sign-in redirect cannot replay a choice.
  status = 'WAITING_CONFIRM'
  count = seq = 9
  writes = []
  await go(approval)
  await approve.click()
  await dialog.waitFor()
  await page.evaluate(() => {
    localStorage.setItem('mb.projectId', 'other')
    window.dispatchEvent(new StorageEvent('storage', { key: 'mb.projectId' }))
  })
  await dialog.waitFor({ state: 'hidden' })
  assert.ok(await approve.isDisabled())
  assert.equal(writes.length, 0)
  await go(approval)
  await approve.click()
  unavailable = true
  await button('批准并继续', dialog).click()
  await page.locator('.approval-alert').first().waitFor()
  await page.waitForTimeout(2200)
  assert.equal(writes.length, 1)
  unavailable = false
  unauthorized = true
  await approve.click()
  await button('批准并继续', dialog).click()
  await page.waitForURL(url => url.pathname === '/login')
  assert.equal(new URL(page.url()).pathname, '/login')
  assert.equal(writes.length, 2)
  evidence.push({ width, projectChangeWrites: 0, transportAttempts: 1, unauthorizedAttempts: 1 })
  await page.close()
}

async function main() {
  if (output) fs.mkdirSync(output, { recursive: true })
  const { preview } = await import(pathToFileURL(path.join(path.dirname(vite), 'dist/node/index.js')))
  const server = await preview({ root, configFile: false, logLevel: 'error', preview: { host: '127.0.0.1', port: 0 } })
  let browser
  try {
    browser = await chromium.launch({
      ...(process.env.UI_BROWSER ? { executablePath: process.env.UI_BROWSER } :
        { channel: process.env.BROWSER_CHANNEL || 'chrome' }),
      ignoreDefaultArgs: ['--headless=old'],
      args: ['--headless=new'],
    })
    const base = 'http://127.0.0.1:' + server.httpServer.address().port
    for (const [width, height] of [[390, 844], [1280, 720]]) await verify(browser, base, width, height)
    assert.deepEqual(errors, [])
    console.log(JSON.stringify(evidence))
    if (output) fs.writeFileSync(path.join(output, 'checks.json'), JSON.stringify(evidence, null, 2))
  } finally {
    await browser?.close()
    server.httpServer.closeAllConnections()
    server.httpServer.close()
  }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
