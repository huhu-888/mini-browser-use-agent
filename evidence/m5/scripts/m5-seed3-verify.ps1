$ErrorActionPreference = 'Stop'
$Base = 'http://localhost:8080'

function Call([string]$Method, [string]$Path, [string]$Token, [string]$Project, [string]$Json) {
    $args = @('-s', '-X', $Method, "$Base$Path", '-H', 'Content-Type: application/json')
    if ($Token) { $args += @('-H', "Authorization: Bearer $Token") }
    if ($Project) { $args += @('-H', "X-Project-Id: $Project") }
    if ($Json) {
        $f = Join-Path $env:TEMP ("s3body_" + [guid]::NewGuid().ToString('N') + '.json')
        [IO.File]::WriteAllText($f, $Json, (New-Object System.Text.UTF8Encoding($false)))
        $args += @('--data-binary', "@$f")
    }
    $o = Join-Path $env:TEMP ("s3resp_" + [guid]::NewGuid().ToString('N') + '.json')
    $args += @('-o', $o, '-w', '%{http_code}')
    $code = [int](& curl.exe @args)
    return @{ Status = $code; Body = [IO.File]::ReadAllText($o, [Text.Encoding]::UTF8) }
}
function J($h) { $h.Body | ConvertFrom-Json }

# 全新账号：保证项目是空的，才会触发 seeded 3 条
$email = "m5-seed3-$([guid]::NewGuid().ToString('N').Substring(0,10))@test.local"
$null = Call 'POST' '/api/auth/register' $null $null (@{ email = $email; password = 'Passw0rd!2026' } | ConvertTo-Json -Compress)
$token = (J (Call 'POST' '/api/auth/login' $null $null (@{ email = $email; password = 'Passw0rd!2026' } | ConvertTo-Json -Compress))).token
$projectId = (J (Call 'POST' '/api/projects' $token $null (@{ name = '种子验证 ' + (Get-Date).ToString('HHmmss') } | ConvertTo-Json -Compress))).id
Write-Host "账号 $email`n项目 $projectId" -ForegroundColor Cyan

# 第一次读列表 = 触发种子
$list = J (Call 'GET' '/api/workflows?size=50' $token $projectId $null)
Write-Host "列表 total=$($list.total)" -ForegroundColor Cyan

$i = 0
foreach ($w in $list.items) {
    $i++
    Write-Host "`n===== [$i] $($w.name) =====" -ForegroundColor Yellow
    $detail = J (Call 'GET' "/api/workflows/$($w.id)" $token $projectId $null)
    $params = @{}
    foreach ($p in $detail.inputParams) { if ($p.default) { $params[$p.name] = $p.default } }
    Write-Host ("  目标模板: " + $detail.goalTemplate)
    Write-Host ("  起始模板: " + $detail.startUrlTemplate)
    Write-Host ("  参数: " + (($params.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" }) -join ', '))

    $body = @{ params = $params } | ConvertTo-Json -Compress -Depth 5
    $run = Call 'POST' "/api/workflows/$($w.id)/run" $token $projectId $body
    if ($run.Status -ne 202) {
        Write-Host ("  ✗ 运行未被受理 HTTP " + $run.Status + " " + $run.Body) -ForegroundColor Red
        continue
    }
    $r = J $run
    Write-Host "  受理 202 taskId=$($r.taskId) runId=$($r.runId)"

    $deadline = (Get-Date).AddSeconds(240)
    do {
        Start-Sleep -Seconds 3
        $d = J (Call 'GET' "/api/runs/$($r.runId)" $token $projectId $null)
        if ($d.status -in @('SUCCEEDED','FAILED','CANCELED','TIMEOUT','BLOCKED')) { break }
    } while ((Get-Date) -lt $deadline)

    $color = if ($d.status -eq 'SUCCEEDED') { 'Green' } else { 'Red' }
    Write-Host ("  终态 " + $d.status + "  steps=" + $d.stepsUsed + "  tokens=" + $d.tokensUsed + "  fail=" + $d.failReason) -ForegroundColor $color
    if ($d.result) { Write-Host ("  结果 " + ($d.result | ConvertTo-Json -Compress -Depth 5)) }
}
