# M6 Week2 自测证据

本目录保存 M6 Week2 自测记录（`m6/design/M6-Week2-自测记录-v0.1.md`）中引用的 JSON 与截图，随代码一起提交，方便在分支/PR 中直接复查。

## 文件清单

- `load-redeem-redis-e2e.json`：2026-12-16 本机真实 Redis 6380 的 C5 `load → redeem → 二次 redeem 410` 验证记录。
- `c6-eval-e2e.json`：2026-12-16 C6 评测中心（mock runner）创建 → 终态 → 任务 → 报告 → 取消 409 的端到端记录。
- `frontend-ui-e2e.json`：2026-12-16 第一轮前端 UI 验收（旧的手工项目 ID 输入流程）。
- `frontend-ui-e2e-login.json`：2026-12-19 接入 M1 统一登录会话后的前端 UI 验收。
- `frontend-profiles-c5-entries.json`：2026-12-19 `/profiles` 补齐 C5 四个前端入口（详情/更新登录态/验证/加载）后的验收。
- `frontend-profiles-c5-fixes.json`：2026-12-19 PR #51 复检（load 无密文 409、verify 占位标注、EXPIRED 禁用加载）的真实验收与截图索引。
- `frontend-*.png`：上述前端验收的页面截图，文件名与对应 JSON 中的 `screenshot*` 字段一致。

## 环境口径

- 前端验收使用 H2 内存库 + `--app.profile.ref-store=memory`（仅本地 UI 自测；重启后数据清空）。
- `load-redeem-redis-e2e.json` 使用本机临时 Redis 6380 和 `--app.profile.ref-store=redis`，与 M2 redeem 实现同端口联调。
- 评测使用 C6 mock runner；真实 M3 联调待 M3 落地后补充。

## 复现命令（PowerShell）

```powershell
# 服务端全量测试
.\mvnw.cmd -q -pl apps/server "-DargLine=-Djdk.attach.allowAttachSelf=true" test

# 契约与前端构建
npm run check

# 本机 UI 验收（H2 + memory ref-store；Vite 5173）
$env:SERVICE_TOKEN = 'demo-service-token'
$env:SERVICE_TOKEN_PROJECT_ID = '<真实 projects.id>'
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar --app.profile.ref-store=memory
npm --prefix apps/web run dev
```

注意：本机 `npm run build` 曾因 esbuild 临时目录权限报 Access denied，可将 `TMP`/`TEMP` 指向工作区 `.tmp/esbuild`。
