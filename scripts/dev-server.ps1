# 后端一键启动（8080）：读根目录 .env → 检查端口 → ./mvnw spring-boot:run
#
# 为什么需要这个脚本：Spring Boot 不读 .env，直接 ./mvnw spring-boot:run 会因为缺
# JWT_SECRET 启动失败（该值没有兜底）。这里把 .env 逐行灌进当前进程环境，
# 用法就变成一行：npm run dev:server
#
# 用 mvnw 而不是 java -jar：改完代码不用先 package，省一步。

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$envFile = Join-Path $root '.env'
if (-not (Test-Path $envFile)) {
    Write-Host '缺少 .env：先复制 .env.example 为 .env，至少填 JWT_SECRET 与 DEEPSEEK_API_KEY' -ForegroundColor Red
    exit 1
}

# 逐行 KEY=VALUE 导入；跳过空行与 # 注释；值里含 = 也完整保留
Get-Content $envFile | ForEach-Object {
    if ($_ -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.*)$') {
        $k = $Matches[1]
        $v = $Matches[2].Trim()
        if ($v -ne '') { [Environment]::SetEnvironmentVariable($k, $v, 'Process') }
    }
}

if (-not $env:JWT_SECRET) {
    Write-Host '.env 里没有 JWT_SECRET：该值没有兜底，服务会启动失败' -ForegroundColor Red
    exit 1
}

$busy = Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue
if ($busy) {
    Write-Host "8080 已被 PID $($busy[0].OwningProcess) 占用，先停掉再启动" -ForegroundColor Red
    exit 1
}

$mode = if ($env:M5_M3_MODE) { $env:M5_M3_MODE } else { 'mock（默认，不真跑模型）' }
Write-Host "启动 server: 8080  M5_M3_MODE=$mode  M3_BASE_URL=$($env:M3_BASE_URL)" -ForegroundColor Cyan
Write-Host '就绪判断：日志出现 Started ServerApplication，或 curl http://localhost:8080/api/health' -ForegroundColor DarkGray

& (Join-Path $root 'mvnw.cmd') -pl apps/server spring-boot:run
