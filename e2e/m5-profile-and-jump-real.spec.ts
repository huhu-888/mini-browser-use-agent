import { expect, test, type APIRequestContext, type Page } from '@playwright/test'

/**
 * 真链路的两个验收细节，mock 模式验不了：
 * 1. Profile 版本失效时，页面给的是「去重选 Profile」而不是笼统的「运行失败」；
 * 2. 运行后「去 M3 任务详情」真的能落到那条任务上（mock 返回的 taskId 是假的，跳过去必 404）。
 *
 * 为什么要开开关才跑：这两条要真实 M3 + browser-worker + 模型 Key，CI 里没有，
 * 也不该让每张 PR 花一次模型调用。默认跳过，本地/验收前用
 *   $env:M5_E2E_REAL='1'; npx playwright test e2e/m5-profile-and-jump-real.spec.ts
 * 且必须先手动起 8080（M5_M3_MODE=http）与 8081（worker）——Playwright 会复用已在跑的后端，
 * 不会替你把 mock 的后端起上来。
 */
const API = 'http://localhost:8080'
const REAL = process.env.M5_E2E_REAL === '1'

test.skip(!REAL, '真链路用例：需要 M5_M3_MODE=http 的后端 + worker + 模型 Key，设 M5_E2E_REAL=1 才跑')

/** 造一个干净的账号 + 项目：每次用新邮箱，避免上一轮模板混进列表。 */
async function seed(request: APIRequestContext) {
  const email = `m5-real-${Date.now()}-${Math.random().toString(16).slice(2, 8)}@test.local`
  const password = 'Passw0rd!2026'
  const reg = await request.post(`${API}/api/auth/register`, { data: { email, password } })
  expect(reg.status(), '注册应 201').toBe(201)

  const login = await request.post(`${API}/api/auth/login`, { data: { email, password } })
  expect(login.status(), '登录应 200').toBe(200)
  const token = (await login.json()).token as string

  const project = await request.post(`${API}/api/projects`, {
    headers: { Authorization: `Bearer ${token}` },
    data: { name: `M5 真链路 ${Date.now()}` },
  })
  expect(project.status(), '建项目应 201').toBe(201)
  return { token, projectId: (await project.json()).id as string }
}

async function createTemplate(
  request: APIRequestContext,
  token: string,
  projectId: string,
  body: Record<string, unknown>,
) {
  const res = await request.post(`${API}/api/workflows`, {
    headers: { Authorization: `Bearer ${token}`, 'X-Project-Id': projectId },
    data: body,
  })
  expect(res.status(), `建模板应 201，实际 ${res.status()}：${await res.text()}`).toBe(201)
  return (await res.json()).id as string
}

/**
 * 直接种 localStorage 而不是点登录表单：这两条用例验的是 M5 页面，不是 M1 登录。
 * 用 addInitScript 在页面脚本之前写入，否则路由守卫会先把人踢回 /login。
 */
async function asLoggedIn(page: Page, token: string, projectId: string) {
  await page.addInitScript(
    ([t, p]) => {
      window.localStorage.setItem('mb.token', t)
      window.localStorage.setItem('mb.projectId', p)
    },
    [token, projectId],
  )
}

test('Profile 版本失效时给「重新选择」引导，不是笼统失败', async ({ page, request }) => {
  const { token, projectId } = await seed(request)

  // 绑一个不存在的 Profile：M3 的 TaskService 对「Profile 不存在/版本不可用」统一返
  // 400 profile-version-invalid（m3/service/TaskService.java:190/204），正好是页面要分支的码
  const workflowId = await createTemplate(request, token, projectId, {
    name: '绑定不存在 Profile 的模板',
    goalTemplate: '打开 example.com，记录页面标题',
    startUrlTemplate: 'https://example.com',
    profileId: 'prof_doesnotexist',
    profileVersion: 1,
  })

  await asLoggedIn(page, token, projectId)
  await page.goto(`/workflows/${workflowId}`)
  await page.getByRole('button', { name: '运行' }).click()

  await expect(
    page.getByText('模板绑定的 Profile 版本已失效，请编辑模板重新选择 Profile'),
  ).toBeVisible()

  // 顺带确认没有把 400 的语义丢掉、退化成通用文案
  await expect(page.getByText('运行失败')).toHaveCount(0)
})

test('运行后「去 M3 任务详情」能落到这条任务上', async ({ page, request }) => {
  const { token, projectId } = await seed(request)

  const workflowId = await createTemplate(request, token, projectId, {
    name: '跳转核对模板',
    goalTemplate: '打开 {site}，记录页面标题',
    startUrlTemplate: 'https://{site}',
    inputParams: [{ name: 'site', type: 'string', required: true, default: 'example.com' }],
    maxSteps: 8,
    deadlineSeconds: 180,
  })

  await asLoggedIn(page, token, projectId)
  await page.goto(`/workflows/${workflowId}`)
  await page.getByRole('button', { name: '运行' }).click()

  // 真跑一次（模型 + 浏览器），拿到真实 taskId 才有资格谈跳转
  const jump = page.getByRole('button', { name: '去 M3 任务详情看执行过程' })
  await expect(jump).toBeVisible({ timeout: 30_000 })
  await jump.click()

  await expect(page).toHaveURL(/\/tasks\/[0-9a-f-]{36}$/)
  // 目标页必须真把任务加载出来：404 时页面显示「任务不存在」
  await expect(page.getByText('任务不存在')).toHaveCount(0)
  // 用 .page-title 而不是 getByText：goal 在标题和 meta 里各出现一次，getByText 会撞严格模式
  await expect(page.locator('.page-title')).toHaveText('打开 example.com，记录页面标题')

  // 历史里的「去 M3 查看」走的是同一个 taskId，回列表点一次确认两条入口一致
  await page.goto(`/workflows/${workflowId}`)
  await expect(page.locator('.history')).toContainText('打开 example.com，记录页面标题')
  await page.locator('.history').getByRole('button', { name: '去 M3 查看' }).first().click()
  await expect(page).toHaveURL(/\/tasks\/[0-9a-f-]{36}$/)
  await expect(page.getByText('任务不存在')).toHaveCount(0)
})
