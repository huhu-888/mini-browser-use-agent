// 从仓库根目录执行。仅连接本机临时 server、browser-worker、测试页和模型替身。
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createCipheriv, createHash, randomBytes, randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdtemp } from 'node:fs/promises'
import { createServer } from 'node:http'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'

const local = port => 'http://127.0.0.1:' + port
const secret = () => randomBytes(32).toString('hex')
const processes = []
const headers = { 'Content-Type': 'application/json' }
const results = { startedAt: new Date().toISOString(), model: 'local scripted decisions', runs: [] }
const title = 'M3 test ' + randomUUID().slice(0, 8)
const color = 'blue-' + randomUUID().slice(0, 6)
const key = randomBytes(32)
let base, page, actions, sawTitle, expectedTitle, firstDecision, pause

// 只有真实浏览器读到本次生成的标题后，模型替身才会返回 finish。
const testVision = process.argv.includes('--vision')
const slowDecision = process.argv.includes('--slow-decision')
let delayFirstExtract = slowDecision
let imageRequests = 0
const privacyCheck = process.argv.includes('--privacy')
if (privacyCheck) assert.ok(process.argv.includes('--handoff'), 'use --privacy with --handoff')
const privacy = { passwordPageRequests: 0, otpOnlyPageRequests: 0, publicParagraphs: 0,
  sensitiveMarkersSent: 0, privatePageImagesSent: 0 }
let navigationGate, loginFixture = false, handoff
const fixture = createServer(async (req, res) => {
  if (req.url === '/login') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    return res.end('<title>Sign in | Account Security</title><p>Session expired. Please sign in again.</p>' +
      '<input type="password"><button>Sign in</button>')
  }
  if (req.url === '/typed' && handoff) {
    handoff.typed = true
    return res.writeHead(204).end()
  }
  if (req.url === '/input-first' && handoff) {
    if (typeof handoff.firstInputAckAt !== 'number') handoff.firstInputAckAt = performance.now()
    return res.writeHead(204).end()
  }
  if (req.url === '/sample') {
    if (navigationGate) await navigationGate()
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    return res.end('<title>' + title + '</title><h1>' + title + '</h1><p>Replay check' +
      (privacyCheck ? ' PUBLIC_PARAGRAPH apiKey=BODY_SAMPLE' : '') + '</p>' +
      (privacyCheck ? (handoff?.mode === 'running'
        ? '<input type="password" role="textbox" value="FIELD_SECRET">'
        : '<input autocomplete="one-time-code" aria-label="Code" value="CODE_SECRET">') +
        '<input aria-label="Query" value="PUBLIC_TEXT">' : '') +
      (handoff ? '<input id="field" style="position:absolute;top:160px;left:40px;width:450px;height:65px">' +
        '<script>field.oninput=()=>{if(!field.firstInputAckSent){field.firstInputAckSent=true;fetch("/input-first",{method:"POST"})}document.title=field.value;if(field.value==="' + handoff.marker +
        '") fetch("/typed")}</script>' : '') +
      '<script>const c=localStorage.getItem("theme"); if(c) document.title+=" "+c;' +
      (loginFixture ? 'if(c) document.body.insertAdjacentHTML("beforeend","<button>Log out</button>");' : '') + '</script>')
  }
  if (req.url !== '/chat/completions') return res.writeHead(404).end()
  let input = ''
  for await (const part of req) input += part
  if (privacyCheck) {
    if (/FIELD_SECRET|CODE_SECRET|BODY_SAMPLE/.test(input)) privacy.sensitiveMarkersSent++
    if (input.includes('PUBLIC_PARAGRAPH')) privacy.publicParagraphs++
    if (input.includes('PUBLIC_TEXT')) {
      if (input.includes('data:image/')) privacy.privatePageImagesSent++
      if (handoff?.mode === 'running') privacy.passwordPageRequests++
      if (handoff?.mode === 'confirmation') privacy.otpOnlyPageRequests++
    }
    if (privacy.sensitiveMarkersSent || privacy.privatePageImagesSent) return res.writeHead(400).end()
  }
  if (testVision) {
    const messages = JSON.parse(input).messages
    for (const { content } of messages) {
      if (!Array.isArray(content)) continue
      const image = content.find(part => part.type === 'image_url')
      if (!image) continue
      if (!image.image_url.url.startsWith('data:image/jpeg;base64,/9j/')
          || !content.some(part => part.type === 'text') || input.includes('&sig=')) {
        return res.writeHead(400).end()
      }
      imageRequests++
    }
  }
  if (handoff?.hold && input.includes(title)) {
    // 接管期间让模型保持在决策阶段，归还后旧决策应被作废。
    handoff.hold = false
    handoff.deciding = true
    await Promise.race([handoff.released, delay(20000, undefined, { ref: false })])
    res.writeHead(200, { 'Content-Type': 'application/json' })
    return res.end(JSON.stringify({ choices: [{ message: { content: '{"action":"finish","result":{"stale":true}}' } }] }))
  }
  if (input.includes(expectedTitle)) sawTitle = true
  // 人工接管发生在模型思考期间。交还时执行器会重新观察页面、重新请求导航。
  const action = pause ? actions[0] : actions.shift()
  if (pause) {
    pause = false
    firstDecision = true
  }
  if (!action || (action.action === 'finish' && !sawTitle)) return res.writeHead(400).end()
  if (delayFirstExtract && action.action === 'extract') {
    delayFirstExtract = false
    await delay(3000)
  } else {
    await delay(850)
  }
  res.writeHead(200, { 'Content-Type': 'application/json' })
  res.end(JSON.stringify({ choices: [{ message: { content: JSON.stringify(action) } }],
    usage: { prompt_tokens: 10, completion_tokens: 3 } }))
})

async function port() {
  const server = createServer()
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const value = server.address().port
  await new Promise(resolve => server.close(resolve))
  return value
}

async function start(name, number, extra) {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) =>
    /^(path|java_home|windir|systemroot|temp|tmp|home|userprofile|localappdata|appdata|lang|playwright_browsers_path|playwright_skip_validate_host_requirements)$/i.test(key)))
  const child = spawn('java', ['-Dfile.encoding=UTF-8', '-jar', 'apps/' + name + '/target/' + name + '-0.1.0-SNAPSHOT.jar',
    '--server.address=127.0.0.1', '--server.port=' + number, '--spring.config.location=classpath:/application.yml'],
    { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], env: { ...env, ...extra } })
  processes.push(child)
  const timer = setTimeout(() => child.kill(), 120000)
  const lines = createInterface({ input: child.stdout })
  child.stderr.resume()
  lines.on('line', line => {
    if (/ERROR|Caused by:|Executable doesn't exist/.test(line)) console.error(name, line.slice(0, 500))
  })
  for await (const line of lines) {
    if (line.includes('Started ') && line.includes('Application in ')) {
      clearTimeout(timer)
      child.stdout.resume()
      return child
    }
  }
  clearTimeout(timer)
  throw new Error(name + ' did not start')
}

async function request(path, body, expected = 200, method = body === undefined ? 'GET' : 'POST') {
  const res = await fetch(base + '/api' + path, { method,
    headers, body: JSON.stringify(body), signal: AbortSignal.timeout(35000) })
  const reply = await res.json()
  assert.equal(res.status, expected, path + ' HTTP ' + res.status + ' ' + (reply.code || reply.title || ''))
  return reply
}

async function verifyRun(runId, source, steps = 2) {
  const path = '/runs/' + runId
  let run
  for (let i = 0; i < 200; i++) {
    run = await request(path)
    if (run.finishedAt) break
    await delay(300)
  }
  assert.equal(run.status, 'SUCCEEDED', source + ' ' + run.status + ' ' + run.errorCode + ' ' + run.errorMessage)
  assert.ok(sawTitle)
  assert.equal(run.result.title, expectedTitle)
  const { items: events } = await request(path + '/events')
  const { items: artifacts } = await request(path + '/artifacts?kind=SCREENSHOT')
  assert.equal(events.at(-1).type, 'run.finished')
  if (source === 'case') {
    assert.deepEqual(events.filter(e => e.type.startsWith('human.') || e.type === 'agent.action')
      .map(e => e.type), ['human.takeover', 'human.return', 'agent.action', 'agent.action'])
  }
  assert.ok(events.every((e, i) => e.seq === i + 1 && !e.screenshotKey?.startsWith('obs-')))
  const shots = events.filter(e => e.type === 'artifact.screenshot')
  const extra = shots.filter(e => e.payload?.captureReason === 'decision')
  if (slowDecision && source === 'case') {
    assert.ok(extra.length > 0 && extra.every(e => e.step === 1), '慢决策期间应在已完成的第 1 步留图')
  } else {
    assert.equal(extra.length, 0)
  }
  assert.deepEqual(shots.filter(e => !extra.includes(e)).map(e => e.step),
    Array.from({ length: steps }, (_, i) => i + 1))
  assert.equal(artifacts.length, steps + extra.length)
  assert.equal(run.stepsUsed, steps)
  assert.ok(events.every(e => Number.isSafeInteger(e.ts) && e.ts >= Date.parse(results.startedAt) && e.ts <= Date.now()))
  assert.equal(events.filter(e => e.type === 'run.finished').length, 1)
  assert.equal(events.filter(e => e.type === 'agent.observe' && e.payload.ok).length, steps)
  assert.equal(shots.length, artifacts.length)
  assert.deepEqual(run.evidenceScreenshots.map(s => s.objectKey), artifacts.map(a => a.artifactKey))
  const images = []
  for (const a of artifacts) {
    const event = events[a.seq - 1]
    assert.equal(event.type, 'artifact.screenshot')
    assert.equal(event.step, a.step)
    assert.equal(event.screenshotKey, a.artifactKey)
    assert.match(a.artifactKey, /^snap-/)
    assert.equal(a.contentPath, '/api' + path + '/artifacts/content?seq=' + a.seq)
    const redirect = await fetch(base + a.contentPath, { headers, redirect: 'manual' })
    assert.equal(redirect.status, 302)
    const url = new URL(redirect.headers.get('location'), base)
    assert.equal(url.origin, base)
    const response = await fetch(url)
    assert.equal(response.status, 200)
    const bytes = Buffer.from(await response.arrayBuffer())
    assert.equal(bytes.readUInt16BE(0), 0xffd8)
    assert.ok(Number.isSafeInteger(a.ts) && a.ts >= Date.parse(results.startedAt) && a.ts <= Date.now())
    images.push({ step: a.step, seq: a.seq, bytes: bytes.length, capturedAt: a.ts, eventTs: event.ts,
      captureReason: event.payload?.captureReason })
  }
  let replay
  for (let i = 0; i < 30; i++) {
    replay = await request(path + '/replay')
    if (replay.replayStatus === 'READY' && replay.recording?.status !== 'RECORDING') break
    await delay(200)
  }
  assert.equal(replay.replayStatus, 'READY')
  const { items: frames } = await request('/sessions/' + run.sessionId + '/recording/frames')
  assert.ok(frames.length)
  const lag = events.filter(e => e.type === 'agent.action').map(e => {
    const offset = e.ts - replay.recording.startedAt
    const previous = frames.filter(f => f.offsetMs <= offset).at(-1)
    assert.ok(previous, 'missing recording frame before action')
    return offset - previous.offsetMs
  })
  assert.equal(lag.length, steps)
  assert.ok(lag.every(ms => ms <= 1000), 'recording alignment ' + lag)
  results.runs.push({ source, runId, status: run.status, steps: run.stepsUsed, events: events.length,
    replay: replay.replayStatus, frames: frames.length, actionLagMs: lag, images,
    usage: events.at(-1).payload.tokensUsed, durationMs: run.durationMs })
}

function plan(withProfile) {
  pause = !withProfile
  expectedTitle = withProfile ? title + ' ' + color : title
  sawTitle = false
  actions = [{ action: 'navigate', args: { url: page } }, { action: 'extract', args: {} },
    { action: 'finish', result: { title: expectedTitle } }]
}

async function checkControl(runId) {
  const path = '/runs/' + runId
  for (let i = 0; i < 400 && !firstDecision; i++) {
    await delay(100)
    if (i % 15 === 0) {
      const run = await request(path)
      assert.ok(!run.finishedAt, 'early stop ' + run.errorCode)
    }
  }
  assert.ok(firstDecision)
  const start = Date.now()
  const human = await request(path + '/takeover', {}, 202)
  const middle = Date.now()
  assert.equal(human.status, 'WAITING_HUMAN')
  const agent = await request(path + '/return', {}, 202)
  const end = Date.now()
  assert.equal(agent.status, 'RUNNING')
  assert.equal(agent.controlVersion, human.controlVersion + 1)
  results.control = { takeoverMs: middle - start, returnMs: end - middle }
  assert.ok(middle - start <= 2000 && end - middle <= 2000)
}

// 仅构造本机测试页的配色偏好，无 Cookie 和用户数据。使用 Worker 约定的存储格式。
async function checkProfile(profile) {
  const state = { cookies: [], origins: [{ origin: new URL(page).origin,
    localStorage: [{ name: 'theme', value: color }] }] }
  const iv = randomBytes(12)
  const cipher = createCipheriv('aes-256-gcm', key, iv)
  const data = Buffer.concat([iv, cipher.update(JSON.stringify(state)), cipher.final(), cipher.getAuthTag()])
  const path = '/profiles/' + profile.profileId
  const stored = await request(path + '/storage-ref', {
    storageStateCipher: data.toString('base64'), expectedVersion: profile.currentVersion, keyVersion: 1,
    sha256: createHash('sha256').update(data).digest('hex')
  }, 200, 'PUT')
  const publicPage = await request(path + '/verify', {})
  results.publicProbe = publicPage.result
  if (process.argv.includes('--c5')) assert.equal(publicPage.result, 'UNKNOWN')
  loginFixture = true
  const verified = await request(path + '/verify', {})
  assert.equal(verified.profileStatus, 'VALID')
  assert.equal(verified.profileVersion, stored.currentVersion)
  results.profile = { version: stored.currentVersion, state: verified.profileStatus, fixture: 'local theme with Log out' }
  return { profileId: profile.profileId, profileVersion: stored.currentVersion }
}

async function startRedis() {
  const number = await port()
  const cwd = await mkdtemp('apps/server/target/m3-redis-')
  const child = spawn('redis-server', ['--bind', '127.0.0.1', '--port', String(number),
    '--save', '', '--appendonly', 'no'], { cwd, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] })
  processes.push(child)
  child.stderr.resume()
  const timer = setTimeout(() => child.kill(), 15000)
  for await (const line of createInterface({ input: child.stdout })) {
    if (/Ready to accept connections/i.test(line)) {
      clearTimeout(timer)
      child.stdout.resume()
      return String(number)
    }
  }
  clearTimeout(timer)
  throw new Error('Local Redis did not start')
}

// 用本机第二个测试身份验证 M1 对 M3 的保护，只记录状态和业务码。
async function checkIsolation(runId) {
  const account = { email: 'outsider@test.local', password: secret() }
  const auth = async (path, expected) => {
    const res = await fetch(base + '/api/auth/' + path, { method: 'POST',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(account) })
    assert.equal(res.status, expected)
    return res.json()
  }
  await auth('register', 201)
  const outsider = 'Bearer ' + (await auth('login', 200)).token
  const path = '/runs/' + runId
  async function rejected(suffix, authHeaders, expected, method = 'GET') {
    const res = await fetch(base + '/api' + path + suffix, { headers: authHeaders, method })
    assert.equal(res.status, expected, suffix)
    const problem = await res.json()
    const code = problem.code || problem.title
    if (expected === 403) assert.equal(code, 'project-mismatch')
    return { status: res.status, code }
  }
  const other = { ...headers, Authorization: outsider }
  results.isolation = {
    anonymous: await rejected('', {}, 401),
    noProject: await rejected('/events', { Authorization: headers.Authorization }, 403),
    foreignRead: await rejected('/artifacts', other, 403),
    foreignWrite: await rejected('/takeover', other, 403, 'POST')
  }
}

// 由浏览器请求抵达测试页触发接管，确保导航未结束。两次接管必须一胜一拒。
async function checkDuringNavigation(task) {
  plan(false)
  pause = false
  actions.splice(1, 0, { action: 'wait', args: { ms: 500 } })
  let arrived, release
  const started = new Promise(resolve => { arrived = resolve })
  const pending = new Promise(resolve => { release = resolve })
  navigationGate = async () => { arrived(); await pending }
  try {
    const run = await request('/runs', { goal: task.goal, startUrl: page }, 202)
    const runId = run.runId
    const path = '/runs/' + runId
    let timer
    try {
      await Promise.race([started, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error('navigation did not start')), 65000)
      })])
    } finally {
      clearTimeout(timer)
    }
    const prefix = (await request(path + '/events')).items
    assert.equal(prefix.at(-1).type, 'agent.action')
    assert.equal(prefix.at(-1).action, 'navigate')
    const start = Date.now()
    const transfers = Promise.all([1, 2].map(async () => {
      const res = await fetch(base + '/api' + path + '/takeover', { method: 'POST', headers,
        body: '{}', signal: AbortSignal.timeout(10000) })
      return { status: res.status, elapsedMs: Date.now() - start, body: await res.json() }
    }))
    await delay(180)
    const beforeRelease = await request(path)
    const heldMs = Date.now() - start
    release()
    const replies = await transfers
    assert.equal(beforeRelease.status, 'RUNNING')
    assert.deepEqual(replies.map(r => r.status).sort(), [202, 409])
    const winner = replies.find(r => r.status === 202)
    const loser = replies.find(r => r.status === 409)
    assert.equal(loser.body.code || loser.body.title, 'session-state-conflict')
    assert.equal(winner.body.status, 'WAITING_HUMAN')
    assert.ok(winner.elapsedMs >= heldMs)
    const during = (await request(path + '/events')).items
    assert.deepEqual(during.slice(0, prefix.length), prefix)
    assert.deepEqual(during.slice(prefix.length).map(e => e.type),
      ['agent.observe', 'artifact.screenshot', 'human.takeover'])
    const returnedAt = Date.now()
    const back = await request(path + '/return', {}, 202)
    const returnMs = Date.now() - returnedAt
    assert.equal(back.status, 'RUNNING')
    assert.equal(back.controlVersion, winner.body.controlVersion + 1)
    results.inFlight = { runId, heldMs, takeoverMs: winner.elapsedMs, returnMs,
      responses: replies.map(r => r.status), rejectedCode: loser.body.code || loser.body.title,
      versions: [beforeRelease.controlVersion, winner.body.controlVersion, back.controlVersion] }
    assert.ok(winner.elapsedMs <= 2000 && returnMs <= 2000, JSON.stringify(results.inFlight))
    await verifyRun(runId, 'manual', 3)
    const { items } = await request(path + '/events')
    assert.deepEqual(items.slice(0, during.length), during)
    assert.deepEqual(items.filter(e => e.type === 'agent.action').map(e => e.action), ['navigate', 'wait', 'extract'])
    assert.deepEqual(items.filter(e => e.type.startsWith('human.')).map(e => e.type), ['human.takeover', 'human.return'])
    results.inFlight.unchangedPrefix = during.length
  } finally {
    navigationGate = undefined
    release()
  }
}

async function testApi(task) {
  const profile = await request('/profiles', { name: 'Empty profile', site: page }, 201)
  const verification = await request('/profiles/' + profile.profileId + '/verify', {})
  assert.equal(verification.profileStatus, 'UNVERIFIED')
  await request('/runs', { ...task, profileId: profile.profileId, profileVersion: profile.currentVersion }, 400)
  results.emptyProfile = { verify: verification.result, profileStatus: verification.profileStatus, submission: 400 }
  plan(false)
  const first = await request('/runs', task, 202)
  await checkControl(first.runId)
  await verifyRun(first.runId, 'case')
  if (process.argv.includes('--week3')) {
    await checkIsolation(first.runId)
    await checkDuringNavigation(task)
  }
  const binding = await checkProfile(profile)
  plan(true)
  const workflow = await request('/workflows', { name: 'M3 browser check', goalTemplate: task.goal,
    startUrlTemplate: task.startUrl, ...binding }, 201)
  const next = await request('/workflows/' + workflow.id + '/run', { params: {} }, 202)
  await verifyRun(next.runId, 'workflow')
  results.profile.preferenceObserved = sawTitle
  if (process.argv.includes('--c5')) {
    plan(true)
    actions = [{ action: 'navigate', args: { url: page } },
      { action: 'navigate', args: { url: new URL('/login', page).href } }]
    const { runId } = await request('/runs', { ...task, ...binding }, 202)
    let run, meta
    for (let i = 0; i < 150; i++) {
      run = await request('/runs/' + runId)
      if (run.finishedAt) {
        meta = await request('/profiles/' + profile.profileId)
        if (meta.status === 'EXPIRED') break
      }
      await delay(200)
    }
    assert.equal(run.status, 'FAILED')
    assert.equal(run.errorCode, 'LOGIN_REQUIRED')
    assert.equal(run.stepsUsed, 2)
    assert.equal(meta.status, 'EXPIRED')
    assert.deepEqual(run.evidenceScreenshots.map(shot => shot.step), [1, 2, 2])
    assert.equal(new Set(run.evidenceScreenshots.map(shot => shot.objectKey)).size, 3)
    results.logout = { runId, steps: run.stepsUsed, status: run.status, code: run.errorCode,
      profileStatus: meta.status, screenshots: run.evidenceScreenshots.length }
  }
}

try {
  fixture.listen(0, '127.0.0.1')
  await once(fixture, 'listening')
  const mock = local(fixture.address().port)
  page = mock + '/sample'
  const server = await port()
  base = local(server)
  const worker = await port()
  const webPort = process.argv.includes('--ui') || process.argv.includes('--handoff') ? await port() : null
  const publicBase = webPort ? local(webPort) : base
  const redisPort = await startRedis()
  const serviceToken = secret()
  const schema = process.env.M3_SMOKE_PG_SCHEMA
  if (schema) {
    assert.match(schema, /^m3_smoke_[a-z0-9_]{5,40}$/)
    assert.ok(process.env.M3_SMOKE_PG_PASSWORD)
    results.database = 'local PostgreSQL / ' + schema
  }
  const serverEnv = { JWT_SECRET: secret(), SERVICE_TOKEN: serviceToken,
      ...(schema ? { SPRING_PROFILES_ACTIVE: 'postgres', DB_USER: 'minibrowser',
        DB_URL: 'jdbc:postgresql://127.0.0.1:5432/minibrowser?currentSchema=' + schema,
        DB_PASSWORD: process.env.M3_SMOKE_PG_PASSWORD } : process.argv.includes('--c5')
        // Windows 结束子进程时可能不会运行 JVM 关闭钩子，项目成员关系要在重启前落盘。
        ? { SPRING_DATASOURCE_URL: 'jdbc:h2:file:./apps/server/target/smoke-' + randomUUID() + ';WRITE_DELAY=0' } : {}),
      REDIS_HOST: '127.0.0.1', REDIS_PORT: redisPort,
      M3_CONTRACT_BASE_URL: base + '/api', M4_CONTRACT_BASE_URL: base + '/api', M5_M3_MODE: 'http',
      M3_MODEL_VISION_ENABLED: String(testVision || privacyCheck),
      ...(slowDecision ? { M3_DECISION_SNAPSHOT_INTERVAL_MS: '2000' } : {}),
      M3_BASE_URL: base, DEEPSEEK_BASE_URL: mock, DEEPSEEK_API_KEY: secret(), DEEPSEEK_MAX_RETRIES: '0',
      WORKER_BASE_URL: local(worker), WORKER_START_TIMEOUT_MS: '25000',
      OBJECT_STORE_ROOT: 'apps/server/target/replay-smoke/' + randomUUID(),
      M2_WS_PUBLIC_BASE: publicBase.replace(/^http/, 'ws'),
      OBJECT_STORE_PUBLIC_BASE: publicBase + '/api', OBJECT_STORE_SECRET: secret() }
  const [, app] = await Promise.all([
    start('browser-worker', worker, { SERVER_URL: base, SERVICE_TOKEN: serviceToken,
      PROFILE_KEY_V1: key.toString('base64'),
      PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1', CHROMIUM_HEADLESS: 'true' }),
    start('server', server, serverEnv)
  ])
  const account = { email: 'm3@test.local', password: secret() }
  await request('/auth/register', account, 201)
  headers.Authorization = 'Bearer ' + (await request('/auth/login', account)).token
  headers['X-Project-Id'] = (await request('/projects', { name: 'M3 test' }, 201)).id
  if (process.argv.includes('--c5')) {
    // 项目由注册后的用户创建。重启本次脚本创建的进程，以真实项目 ID 限定服务令牌。
    const closed = once(app, 'exit')
    app.kill()
    await closed
    await start('server', server, { ...serverEnv, SERVICE_TOKEN_PROJECT_ID: headers['X-Project-Id'] })
  }
  const { items } = await request('/cases')
  assert.equal(items.length, 5)
  results.cases = items.length
  const item = items.find(c => c.code === 'page-title')
  const goal = item.goalTemplate.replace('{{field}}', item.params[0].defaultValue)
  const task = { caseId: item.caseId, startUrl: page, goal }
  if (webPort) {
    assert.ok(!slowDecision, '--slow-decision 仅用于 API 联调')
    delete results.runs
    const { testUi } = await import('./ui-smoke.mjs')
    plan(false)
    pause = false
    actions.splice(1, 0, { action: 'wait', args: { ms: 2500 } })
    function prepareApproval() {
      assert.ok(sawTitle)
      plan(false)
      pause = false
      actions.splice(1, 0, { action: 'ask_human', question: '是否继续读取测试页标题？' })
    }
    function prepareHandoff(mode) {
      plan(false)
      pause = false
      const state = { mode, marker: 'm3' + randomBytes(3).toString('hex'), hold: mode === 'running', firstInputAckAt: null }
      state.released = new Promise(resolve => { state.release = resolve })
      handoff = state
      expectedTitle = state.marker
      actions.at(-1).result.title = expectedTitle
      if (privacyCheck) actions.at(-1).result.items = [{ accessToken: 'RESULT_SAMPLE', count: 3 }]
      if (mode === 'confirmation') actions.splice(1, 0, { action: 'ask_human', question: '需要人工输入' })
      return state
    }
    results.ui = await testUi({ base, webPort, account, sample: page, expectedTitle, goal, request, prepareApproval,
      prepareHandoff: process.argv.includes('--handoff') ? prepareHandoff : undefined })
    assert.ok(sawTitle)
  } else {
    await testApi(task)
  }
  if (testVision) {
    assert.ok(imageRequests > 0, 'expected a local JPEG in the model request')
    results.jpegRequests = imageRequests
  }
  if (privacyCheck) {
    assert.ok(privacy.passwordPageRequests >= results.ui.handoffs.length / 2)
    assert.ok(privacy.otpOnlyPageRequests >= results.ui.handoffs.length / 2)
    assert.ok(privacy.publicParagraphs >= results.ui.handoffs.length)
    assert.equal(privacy.sensitiveMarkersSent, 0)
    assert.equal(privacy.privatePageImagesSent, 0)
    results.privacy = privacy
  }
  console.log(JSON.stringify({ ...results, finishedAt: new Date().toISOString() }, null, 2))
} finally {
  for (const child of processes) child.kill()
  fixture.close()
  fixture.closeAllConnections()
}
