# browser-worker 一键启动（8081）：设浏览器目录 → 读 .env → 检查端口 → 起 worker
#
# 为什么必须设 PLAYWRIGHT_BROWSERS_PATH：默认目录在受限环境下不可写
# （EPERM: operation not permitted, mkdir 'C:\Users\<user>\AppData\Local\ms-playwright'），
# 装到用户缓存目录里才成功，这一份也是 server/M3 跑真链路时实际用的那份。
#
# 为什么要读 .env：带 profileRef 的会话需要 SERVICE_TOKEN / PROFILE_KEY_V*，
# 少了这两个 worker 能起来但恢复登录态会失败。

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$envFile = Join-Path $root '.env'
if (Test-Path $envFile) {
    Get-Content $envFile | ForEach-Object {
        if ($_ -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.*)$') {
            $k = $Matches[1]
            $v = $Matches[2].Trim()
            if ($v -ne '') { [Environment]::SetEnvironmentVariable($k, $v, 'Process') }
        }
    }
}

if (-not $env:PLAYWRIGHT_BROWSERS_PATH) {
    $env:PLAYWRIGHT_BROWSERS_PATH = Join-Path $env:USERPROFILE '.cache\ms-playwright'
}
if (-not (Test-Path $env:PLAYWRIGHT_BROWSERS_PATH)) {
    New-Item -ItemType Directory -Force -Path $env:PLAYWRIGHT_BROWSERS_PATH | Out-Null
}

$jar = Join-Path $root 'apps/browser-worker/target/browser-worker-0.1.0-SNAPSHOT.jar'
if (-not (Test-Path $jar)) {
    Write-Host 'worker 的 jar 不存在：先跑 npm run build:java' -ForegroundColor Red
    exit 1
}

$busy = Get-NetTCPConnection -LocalPort 8081 -State Listen -ErrorAction SilentlyContinue
if ($busy) {
    Write-Host "8081 已被 PID $($busy[0].OwningProcess) 占用，先停掉再启动" -ForegroundColor Red
    exit 1
}

Write-Host "启动 browser-worker: 8081  浏览器目录=$env:PLAYWRIGHT_BROWSERS_PATH" -ForegroundColor Cyan
Write-Host '首次启动会自动下载 Firefox/WebKit，期间建会话会超时；演示前先随便跑一次预热。' -ForegroundColor DarkGray

& java -jar $jar
