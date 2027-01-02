# 缺陷说明：M2 `POST /sessions/{id}/act` 偶发 41s 超时，表现为 `worker-unavailable`

- 提交人：李雨寒（M5）
- 日期：2027-01-02
- 影响模块：M2（会话动作调用）→ 上游表现为 M3 任务失败、M5 工作流运行失败
- 严重程度：中（不是必现，但一旦命中就是整条任务失败，且现场很难解释）
- 状态：待 M2 确认

## 一句话

M3 通过 M2 调 `POST /sessions/{sessionId}/act` 时，M2 等了约 41 秒后抛
`WorkerGateway$WorkerUnavailableException`，对外返回 503 `worker-unavailable`；
**同一时段 worker 侧没有任何异常日志**，随后重建会话用同样参数就能成功。

## 现象

M5 里同一个模板、同一组参数连续两次运行失败，第三次/第四次成功：

| 次序 | runId | 终态 | steps | 耗时 | errorCode / errorMessage |
| --- | --- | --- | --- | --- | --- |
| 1 | `644cd101-1100-46d5-b983-a6f474e5a1b4` | FAILED | 1 | 43064ms | `SESSION_LOST` / 浏览器会话丢失: worker-unavailable |
| 2 | `df19e54a-4a54-40df-8612-869d3185aeca` | FAILED | 1 | 43358ms | 同上 |
| 3 | `6f15c4ec-761d-4580-9c11-92fc1aa65098` | SUCCEEDED | 2 | 29857ms | — |
| 4 | `193066d7-445a-4f7d-ac50-9fd000829880` | SUCCEEDED | 2 | 29754ms | — |

相关 sessionId：`220e00e6-48c7-44b2-a454-5ad3070291c2`（第 1 次）、
`f217ad53-729c-404e-b1a2-9d6fd12394df`（第 2 次）。

失败两次的耗时几乎一致（43.1s / 43.4s），像是撞了某个固定超时，而不是随机崩溃。

## 服务端日志（失败那一跳）

```
M2 会话 f217ad53-729c-404e-b1a2-9d6fd12394df 执行动作失败
M2 api.ApiExceptionHandler: 503 worker-unavailable: 浏览器 worker 暂时执行不了这个动作，可稍后重试；若持续如此请重建会话

com.minibrowser.server.m2.worker.WorkerGateway$WorkerUnavailableException: 调用 worker 执行动作失败，sessionId=f217ad53-...
    at com.minibrowser.server.m2.worker.HttpWorkerGateway.act(HttpWorkerGateway.java:189)
    at com.minibrowser.server.m2.service.SessionService.act(SessionService.java:562)
    ...

M3 client.ClientHttpSupport: POST /sessions/f217ad53-.../act 调用失败：HTTP 503，code=worker-unavailable
```

## worker 侧同一时段

```
03:05:47 worker 已启动会话 f217ad53-... (1280x720)（匿名）
03:06:30 worker 已关闭会话 f217ad53-...
```

**没有任何 ERROR / WARN / 异常堆栈**，也没有"动作执行失败""选择器未命中"之类的业务日志。
也就是说动作请求要么在 worker 内部挂住、要么 worker 没收到/没应答，M2 侧等满超时后自行判失败。

## 影响

- M3 把 503 透传成 `SESSION_LOST`，整个任务直接 FAILED，但 `errorMessage` 只有「浏览器会话丢失」，
  看不出是"动作超时"还是"浏览器崩了"，验收现场无法向别人解释。
- M5 只能把这条失败原样展示给用户，无法重试（M5-04 约定不自动重试，避免重复建任务）。

## 建议排查方向（供 M2 参考，非结论）

1. `HttpWorkerGateway.act` 的超时值是多少？41–43 秒是否符合该超时；若符合，为什么 worker 侧无日志。
2. worker 处理 `/act` 的线程池是否可能被占满（前一单会话关闭/录像收尾仍在跑时）？
   观察数据：失败前一次运行的录像收尾日志与下一次会话启动只差几秒。
3. M2 侧 `WorkerGateway$WorkerUnavailableException` 目前丢弃了底层原因（没有 cause），
   建议把 worker 返回体或原始异常 message 一并带出，否则这类问题只能靠猜。

## M5 侧的处理

不改代码，也不加重试：
- 三个示例模板里，两个稳定（1 步完成），命中该缺陷的是第三个变体；
- 演示顺序调整为「模板 1 → 模板 3 → 模板 2」，模板 2 若失败现场重跑一次即可（已实测重跑可成功）。

## 复现材料

- 结果与命令：`evidence/m5/M5-示例模板实测-20270102.md`
- 脚本：`evidence/m5/scripts/m5-seed3-verify.ps1`
- 需要更长日志（含 M2/M3 完整堆栈）时可再跑一次并保留 server 日志。
