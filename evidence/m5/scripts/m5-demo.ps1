# M5 工作流端到端演示脚本（本地，不进 CI）
#
# 为什么是脚本而不是 CI job：这条链路要真实 LLM（M3 决策）、真实 Chromium（browser-worker）
# 和 API Key，CI 里既没有 key、也不该为每个 PR 花一次模型调用。CI 守的是
# WorkflowControllerTest + HttpRunTaskGatewayTest；这里守的是「演示那天别翻车」。
#
# 前置：
#   1. browser-worker 已在 8081（首次启动会下载 Firefox/WebKit，先随便跑一次预热，
#      否则演示现场第一单可能卡在浏览器下载上超时）
#   2. server 已在 8080，且 M5_M3_MODE=http、M3_BASE_URL=http://localhost:8080
#
# 用法：powershell -File evidence\m5\scripts\m5-demo.ps1
# 期望：最后打印 SUCCEEDED，并把 taskId / runId / 页面标题落在 out\ 目录

$ErrorActionPreference = 'Stop'
$Base = 'http://localhost:8080'
$Email = 'm5-demo@test.local'
$Password = 'Passw0rd!2026'
$OutDir = Join-Path $PSScriptRoot 'out'
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

# curl.exe 而不是 Invoke-RestMethod：后者在 Windows PowerShell 里按 ASCII 发中文 body，
# 模板里的中文会变成 ?；响应也按 Latin-1 解，读回来是乱码。落文件 + UTF-8 读最稳。
function Call([string]$Method, [string]$Path, [string]$Token, [string]$Project, [string]$Json) {
    $curlArgs = @('-s', '-X', $Method, "$Base$Path", '-H', 'Content-Type: application/json')
    if ($Token) { $curlArgs += @('-H', "Authorization: Bearer $Token") }
    if ($Project) { $curlArgs += @('-H', "X-Project-Id: $Project") }
    if ($Json) {
        $bodyFile = Join-Path $env:TEMP ("m5body_" + [guid]::NewGuid().ToString('N') + '.json')
        [IO.File]::WriteAllText($bodyFile, $Json, (New-Object System.Text.UTF8Encoding($false)))
        $curlArgs += @('--data-binary', "@$bodyFile")
    }
    $respFile = Join-Path $env:TEMP ("m5resp_" + [guid]::NewGuid().ToString('N') + '.json')
    $curlArgs += @('-o', $respFile, '-w', '%{http_code}')

    $status = & curl.exe @curlArgs
    $text = [IO.File]::ReadAllText($respFile, [Text.Encoding]::UTF8)
    return @{ Status = [int]$status; Body = $text }
}

function Step($msg) { Write-Host "== $msg" -ForegroundColor Cyan }

Step '0. 探活'
$health = Call 'GET' '/api/health' $null $null $null
if ($health.Status -ne 200) { throw "server 未就绪：HTTP $($health.Status)" }
Write-Host "   server $($health.Body)"

Step '1. 注册 / 登录演示账号'
$reg = Call 'POST' '/api/auth/register' $null $null (@{ email = $Email; password = $Password } | ConvertTo-Json -Compress)
if ($reg.Status -ne 201 -and $reg.Status -ne 409) { throw "注册失败 HTTP $($reg.Status)：$($reg.Body)" }
$login = Call 'POST' '/api/auth/login' $null $null (@{ email = $Email; password = $Password } | ConvertTo-Json -Compress)
if ($login.Status -ne 200) { throw "登录失败 HTTP $($login.Status)：$($login.Body)" }
$token = ($login.Body | ConvertFrom-Json).token
Write-Host "   token 长度 $($token.Length)"

Step '2. 建项目（X-Project-Id 必须是本人是成员的项目）'
$project = Call 'POST' '/api/projects' $token $null (@{ name = "M5 演示 $((Get-Date).ToString('HHmmss'))" } | ConvertTo-Json -Compress)
if ($project.Status -ne 201) { throw "建项目失败 HTTP $($project.Status)：$($project.Body)" }
$projectId = ($project.Body | ConvertFrom-Json).id
Write-Host "   projectId $projectId"

Step '3. 建模板（goal / startUrl 都带占位符）'
# 目标写成 example.com 真能做的事：它没有搜索框，写「搜索并记录结果」模型会如实回 blocked。
# 演示要的是「模板 + 参数 → 渲染 → 真跑」，不是考验模型找不存在的功能。
$templateJson = @{
    name              = '演示：打开站点并记录标题'
    description       = 'M5 一期演示模板'
    goalTemplate      = '打开 {site}，记录页面标题和正文第一句'
    startUrlTemplate  = 'https://{site}'
    inputParams       = @(
        @{ name = 'site'; type = 'string'; required = $true; default = 'example.com' }
    )
    maxSteps          = 8
    deadlineSeconds   = 180
} | ConvertTo-Json -Compress -Depth 6
$template = Call 'POST' '/api/workflows' $token $projectId $templateJson
if ($template.Status -ne 201) { throw "建模板失败 HTTP $($template.Status)：$($template.Body)" }
$workflowId = ($template.Body | ConvertFrom-Json).id
Write-Host "   workflowId $workflowId"

Step '4. 运行（真实调 M3 POST /runs → worker 真开浏览器）'
$run = Call 'POST' "/api/workflows/$workflowId/run" $token $projectId (@{ params = @{ site = 'example.com' } } | ConvertTo-Json -Compress -Depth 4)
if ($run.Status -ne 202) { throw "运行未被受理 HTTP $($run.Status)：$($run.Body)" }
$runInfo = $run.Body | ConvertFrom-Json
$taskId = $runInfo.taskId
$runId = $runInfo.runId
Write-Host "   workflowRunId=$($runInfo.workflowRunId) taskId=$taskId runId=$runId"

Step '5. 等执行结束（轮询 GET /api/runs/{runId}，最长 180s）'
$deadline = (Get-Date).AddSeconds(180)
$status = 'QUEUED'
while ((Get-Date) -lt $deadline) {
    $detail = Call 'GET' "/api/runs/$runId" $token $projectId $null
    if ($detail.Status -eq 200) {
        $status = ($detail.Body | ConvertFrom-Json).status
        if ($status -in @('SUCCEEDED', 'FAILED', 'CANCELED', 'TIMEOUT')) { break }
    }
    Start-Sleep -Seconds 3
}
[IO.File]::WriteAllText((Join-Path $OutDir 'run-detail.json'), $detail.Body, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "   终态 $status"

Step '5b. 换参数再跑（验收口径：历史追加，不是覆盖）'
$run2 = Call 'POST' "/api/workflows/$workflowId/run" $token $projectId (@{ params = @{ site = 'example.org' } } | ConvertTo-Json -Compress -Depth 4)
if ($run2.Status -ne 202) { throw "第二次运行未被受理 HTTP $($run2.Status)：$($run2.Body)" }
$runId2 = ($run2.Body | ConvertFrom-Json).runId
Write-Host "   第二次 runId=$runId2"
$deadline = (Get-Date).AddSeconds(180)
while ((Get-Date) -lt $deadline) {
    $detail2 = Call 'GET' "/api/runs/$runId2" $token $projectId $null
    if ($detail2.Status -eq 200) {
        $status2 = ($detail2.Body | ConvertFrom-Json).status
        if ($status2 -in @('SUCCEEDED', 'FAILED', 'CANCELED', 'TIMEOUT')) { break }
    }
    Start-Sleep -Seconds 3
}
[IO.File]::WriteAllText((Join-Path $OutDir 'run-detail-2.json'), $detail2.Body, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "   第二次终态 $status2"

Step '6. 运行历史（留痕：渲染后的 goal + 参数快照）'
$history = Call 'GET' "/api/workflows/$workflowId/runs" $token $projectId $null
Write-Host "   $($history.Body)"
[IO.File]::WriteAllText((Join-Path $OutDir 'run-history.json'), $history.Body, (New-Object System.Text.UTF8Encoding($false)))

if ($status -ne 'SUCCEEDED' -or $status2 -ne 'SUCCEEDED') {
    Write-Host "未成功：详见 $OutDir\run-detail.json / run-detail-2.json" -ForegroundColor Yellow
    exit 1
}
Write-Host "Demo OK：$OutDir\run-detail.json / run-detail-2.json / run-history.json" -ForegroundColor Green
