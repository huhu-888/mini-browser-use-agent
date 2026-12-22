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
const fixture = createServer(async (req, res) => {
  if (req.url === '/sample') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    return res.end('<title>' + title + '</title><h1>' + title + '</h1><p>Replay check</p>' +
      '<script>const c=localStorage.getItem("theme"); if(c) document.title+=" "+c</script>')
  }
  if (req.url !== '/chat/completions') return res.writeHead(404).end()
  let input = ''
  for await (const part of req) input += part
  if (input.includes(expectedTitle)) sawTitle = true
  // 人工接管发生在模型思考期间。交还时执行器会重新观察页面、重新请求导航。
  const action = pause ? actions[0] : actions.shift()
  if (pause) {
    pause = false
    firstDecision = true
  }
  if (!action || (action.action === 'finish' && !sawTitle)) return res.writeHead(400).end()
  await delay(850)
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
      return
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

async function verifyRun(runId, source) {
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
  assert.equal(artifacts.length, 2)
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
    images.push({ step: a.step, seq: a.seq, bytes: bytes.length })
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
  assert.equal(lag.length, 2)
  assert.ok(lag.every(ms => ms <= 1000), 'recording alignment ' + lag)
  results.runs.push({ source, runId, status: run.status, steps: run.stepsUsed, events: events.length,
    replay: replay.replayStatus, frames: frames.length, actionLagMs: lag, images })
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
  const verified = await request(path + '/verify', {})
  assert.equal(verified.profileStatus, 'VALID')
  assert.equal(verified.profileVersion, stored.currentVersion)
  results.profile = { version: stored.currentVersion, state: verified.profileStatus, fixture: 'local theme' }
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
  const binding = await checkProfile(profile)
  plan(true)
  const workflow = await request('/workflows', { name: 'M3 browser check', goalTemplate: task.goal,
    startUrlTemplate: task.startUrl, ...binding }, 201)
  const next = await request('/workflows/' + workflow.id + '/run', { params: {} }, 202)
  await verifyRun(next.runId, 'workflow')
  results.profile.preferenceObserved = sawTitle
}

try {
  fixture.listen(0, '127.0.0.1')
  await once(fixture, 'listening')
  const mock = local(fixture.address().port)
  page = mock + '/sample'
  const server = await port()
  base = local(server)
  const worker = await port()
  const webPort = process.argv.includes('--ui') ? await port() : null
  const publicBase = webPort ? local(webPort) : base
  const redisPort = await startRedis()
  const serviceToken = secret()
  await Promise.all([
    start('browser-worker', worker, { SERVER_URL: base, SERVICE_TOKEN: serviceToken,
      PROFILE_KEY_V1: key.toString('base64'),
      PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1', CHROMIUM_HEADLESS: 'true' }),
    start('server', server, { JWT_SECRET: secret(), SERVICE_TOKEN: serviceToken,
      REDIS_HOST: '127.0.0.1', REDIS_PORT: redisPort,
      M3_CONTRACT_BASE_URL: base + '/api', M4_CONTRACT_BASE_URL: base + '/api', M5_M3_MODE: 'http',
      M3_BASE_URL: base, DEEPSEEK_BASE_URL: mock, DEEPSEEK_API_KEY: secret(), DEEPSEEK_MAX_RETRIES: '0',
      WORKER_BASE_URL: local(worker), WORKER_START_TIMEOUT_MS: '25000',
      OBJECT_STORE_ROOT: 'apps/server/target/replay-smoke/' + randomUUID(),
      M2_WS_PUBLIC_BASE: publicBase.replace(/^http/, 'ws'),
      OBJECT_STORE_PUBLIC_BASE: publicBase + '/api', OBJECT_STORE_SECRET: secret() })
  ])
  const account = { email: 'm3@test.local', password: secret() }
  await request('/auth/register', account, 201)
  headers.Authorization = 'Bearer ' + (await request('/auth/login', account)).token
  headers['X-Project-Id'] = (await request('/projects', { name: 'M3 test' }, 201)).id
  const { items } = await request('/cases')
  assert.equal(items.length, 5)
  results.cases = items.length
  const item = items.find(c => c.code === 'page-title')
  const goal = item.goalTemplate.replace('{{field}}', item.params[0].defaultValue)
  const task = { caseId: item.caseId, startUrl: page, goal }
  if (webPort) {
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
    results.ui = await testUi({ base, webPort, account, sample: page, expectedTitle, goal, request, prepareApproval })
    assert.ok(sawTitle)
  } else {
    await testApi(task)
  }
  console.log(JSON.stringify({ ...results, finishedAt: new Date().toISOString() }, null, 2))
} finally {
  for (const child of processes) child.kill()
  fixture.close()
  fixture.closeAllConnections()
}
