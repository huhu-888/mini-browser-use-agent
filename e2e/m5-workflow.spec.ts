import { expect, test } from '@playwright/test'

/**
 * M5 一期的验收链路，从真实页面点一遍：
 * 注册登录 → 建项目 → 建模板（带 {site} 占位符）→ 运行 → 换参数再运行 → 历史两条。
 *
 * 断言重点不是「页面上有字」，而是三条只有前后端真连起来才成立的事：
 * 1. 运行后拿到 taskId/runId（后端真的提交了，不是前端自己编的）；
 * 2. 历史里记的是**渲染后**的 goal（渲染发生在 M5 服务端，前端改不了）；
 * 3. 换参数再跑是追加新行，不是覆盖旧行。
 */
test('M5：登录 → 建模板 → 运行 → 换参数再跑 → 历史两条', async ({ page }) => {
  // 每次跑用新邮箱：CI 里 H2 是内存库，但本地 reuseExistingServer 时库里可能有上一轮的数据
  const email = `m5-e2e-${Date.now()}@test.local`
  const password = 'Passw0rd!2026'

  // ---- 1. 注册 + 登录 ----
  await page.goto('/login')
  await page.getByText('没有账号？去注册').click()
  await page.getByPlaceholder('you@example.com').fill(email)
  await page.getByPlaceholder('8–72 位可见字符').fill(password)
  await page.getByRole('button', { name: '注册' }).click()
  await expect(page.getByText('注册成功，请用刚设置的密码登录')).toBeVisible()

  await page.getByPlaceholder('8–72 位可见字符').fill(password)
  await page.getByRole('button', { name: '登录' }).click()

  // ---- 2. 没有项目时登录会落到 /settings，先建一个 ----
  // M5 的所有接口都要 X-Project-Id，没项目连模板都建不了
  await expect(page).toHaveURL(/\/settings$/)
  await page.getByPlaceholder('项目名称，1–100 字').fill(`E2E 项目 ${Date.now()}`)
  await page.getByRole('button', { name: '创建' }).click()
  await expect(page.getByText(/已创建并切换为当前项目/)).toBeVisible()

  // ---- 3. 新建模板：goal / startUrl 都带占位符，参数只留一个 site ----
  await page.goto('/workflows')
  await page.getByRole('button', { name: '新建模板' }).click()
  await expect(page).toHaveURL(/\/workflows\/new$/)

  await page.getByPlaceholder('例如，整理图书价格').fill('E2E 演示模板')
  await page.getByPlaceholder('在 {site} 搜索 {keyword}，把前 3 条结果记下来').fill('打开 {site}，记录页面标题')
  await page.getByPlaceholder('https://example.com/search?q={keyword}').fill('https://{site}')

  await page.getByRole('button', { name: '+ 添加参数' }).click()
  await page.getByPlaceholder('参数名').fill('site')
  await page.getByPlaceholder('默认值（可空）').fill('example.com')

  await page.getByRole('button', { name: '保存' }).click()

  // 保存后直接进详情页（运行 + 历史）
  await expect(page).toHaveURL(/\/workflows\/[0-9a-f-]{36}$/)
  await expect(page.getByText('E2E 演示模板')).toBeVisible()

  // ---- 4. 第一次运行 ----
  const siteInput = page
    .locator('.run-form .el-form-item')
    .filter({ hasText: 'site' })
    .locator('input')
  await expect(siteInput).toHaveValue('example.com')

  const runButton = page.getByRole('button', { name: '运行', exact: true })
  await runButton.click()
  await expect(page.getByText(/已提交：taskId/)).toBeVisible()

  const history = page.locator('.history')
  const rows = history.locator('.el-table__body tr')
  await expect(rows).toHaveCount(1)
  // 渲染是服务端做的：历史里必须是替换后的字面值
  await expect(history).toContainText('打开 example.com，记录页面标题')

  // ---- 5. 换参数再运行：追加而不是覆盖 ----
  await siteInput.fill('example.org')
  await runButton.click()
  await expect(rows).toHaveCount(2)

  // 不按行序断言：两次 createdAt 可能落在同一毫秒，排序不稳，但两条内容必须都在
  await expect(history).toContainText('打开 example.org，记录页面标题')
  await expect(history).toContainText('打开 example.com，记录页面标题')
})
