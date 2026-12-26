import { defineConfig, devices } from '@playwright/test'

/**
 * M5 工作流的前端 E2E（登录 → 建模板 → 运行 → 历史追加）。
 *
 * 为什么放在仓库根而不是 apps/web：这条用例要同时拉起 Java 服务和前端 dev server，
 * 是跨 app 的验证，放在任何一侧都会让那一侧多背一个与自己无关的进程。
 *
 * 为什么后端用 M5_M3_MODE=mock：真链路要模型 Key + browser-worker + Chromium，
 * CI 里没有 Key、也不该为每个 PR 花模型 tokens。mock 只替掉「调 M3」那一跳，
 * 登录、鉴权、模板落库、参数渲染、历史追加全是真逻辑——正是 M5 一期要守的部分。
 * 真链路的回归在 evidence/m5/scripts/m5-demo.ps1，本地/验收前跑。
 */
export default defineConfig({
  testDir: './e2e',
  timeout: 90_000,
  // 用例会写同一套 H2 内存库；并行只会让「历史行数」这类断言互相干扰
  fullyParallel: false,
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  reporter: process.env.CI ? [['github'], ['list']] : [['list']],
  use: {
    baseURL: 'http://localhost:5173',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: [
    {
      // CI 里先 `./mvnw -DskipTests package`，这里只负责把 jar 跑起来
      command: 'java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar',
      url: 'http://localhost:8080/api/health',
      // 真链路用例（M5_E2E_REAL=1）必须复用人工起的 http 模式后端：
      // 本机若已设 CI=1，光靠 !process.env.CI 会判定成「不复用」，直接和 8080 撞端口
      reuseExistingServer: !process.env.CI || process.env.M5_E2E_REAL === '1',
      timeout: 180_000,
      env: {
        // JwtConfig 要求 ≥32 字节且不含历史泄露的占位串；这是 E2E 专用值，不是任何环境的密钥
        JWT_SECRET: 'm5-e2e-local-only-secret-0123456789abcdef',
        M5_M3_MODE: 'mock',
      },
    },
    {
      // vite dev 的 /api 代理默认指向 8080（见 apps/web/vite.config.ts）
      command: 'npm --prefix apps/web run dev',
      url: 'http://localhost:5173',
      reuseExistingServer: !process.env.CI || process.env.M5_E2E_REAL === '1',
      timeout: 180_000,
    },
  ],
})
