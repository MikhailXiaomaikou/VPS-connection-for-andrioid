@echo off
setlocal DisableDelayedExpansion
set "YD_SELF=%~f0"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -NonInteractive -Command "$ErrorActionPreference='Stop'; $parts=[IO.File]::ReadAllText($env:YD_SELF,[Text.Encoding]::UTF8) -split '(?m)^# YUNDU-POWERSHELL\r?$',2; if ($parts.Count -ne 2) {exit 2}; & ([scriptblock]::Create($parts[1]))"
if errorlevel 1 (
  echo Windows PowerShell could not finish or open the report. See the message above.
  pause
)
exit /b

# YUNDU-POWERSHELL
# Windows PowerShell 5.1 / Windows 10, 11. Only fixed local executables and arguments are used.
$ErrorActionPreference = 'Stop'
$bin = [IO.Path]::Combine($env:SystemRoot, 'System32')
function Run-Check([string]$tool, [string]$parameters, [int]$limit) {
    $p = New-Object System.Diagnostics.Process
    try {
        $p.StartInfo.FileName = [IO.Path]::Combine($bin, $tool)
        $p.StartInfo.Arguments = $parameters
        $p.StartInfo.UseShellExecute = $false
        $p.StartInfo.CreateNoWindow = $true
        $p.StartInfo.RedirectStandardOutput = $true
        $p.StartInfo.RedirectStandardError = $true
        [void]$p.Start()
        $stdout = $p.StandardOutput.ReadToEndAsync()
        $stderr = $p.StandardError.ReadToEndAsync()
        if (-not $p.WaitForExit($limit * 1000)) {
            try { $p.Kill() } catch {}
            return @{ Code = -2; Text = '' }
        }
        return @{ Code = $p.ExitCode; Text = $stdout.Result }
    } catch {
        return @{ Code = -1; Text = '' }
    } finally {
        $p.Dispose()
    }
}

function Get-LocalStatus {
    $proxy = '未知'
    $pac = '未知'
    $wifi = '未知'
    $tun = '未知'
    try {
        $settings = Get-ItemProperty -LiteralPath 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings'
        $proxy = if ($settings.ProxyEnable -eq 1) { '已开启' } else { '未开启' }
        $pac = if ($settings.AutoConfigURL) { '已配置' } else { '未发现' }
    } catch {}
    try {
        $wifi = '未发现已连接的无线网卡'
        $tun = '未发现'
        foreach ($nic in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
            if ($nic.OperationalStatus -ne 'Up') { continue }
            if ($nic.NetworkInterfaceType -eq 'Wireless80211') {
                $wifi = '已连接，未发现 IPv4 网关'
                try {
                    $gw = $nic.GetIPProperties().GatewayAddresses
                    if ($gw | Where-Object { $_.Address.AddressFamily -eq 'InterNetwork' }) {
                        $wifi = '已连接，有 IPv4 网关'
                    }
                } catch { $wifi = '已连接，网关未知' }
            }
            if (($nic.Name + ' ' + $nic.Description) -match '(?i)clash|mihomo|wintun|wireguard|sing-box|tap-windows|tun2socks') {
                $tun = '发现活动网卡，可能影响直连'
            }
        }
    } catch {}
    return @{ Proxy=$proxy; PAC=$pac; WiFi=$wifi; TUN=$tun }
}

function Get-PingSummary($r) {
    if ($r.Code -eq -1) { return '工具不可用' }
    if ($r.Code -eq -2) { return '检测超时' }
    $count = [regex]::Matches($r.Text, '(?i)\bTTL\s*=\s*\d+').Count
    if ($count -eq 0) { return '未收到有效回包，单凭此项无法判断断网' }
    $times = @()
    foreach ($match in [regex]::Matches($r.Text,'(?i)([=<])\s*(\d+)\s*ms\s+TTL\s*=')) {
        $prefix = if ($match.Groups[1].Value -eq '<') { '<' } else { '' }
        $times += $prefix + $match.Groups[2].Value
    }
    $line = "收到 $count/3 个回包"
    if ($times.Count) { $line += '，往返 ' + ($times -join ' / ') + ' ms' }
    return $line
}

function Get-LookupSummary($r) {
    if ($r.Code -eq -1) { return '工具不可用' }
    if ($r.Code -eq -2) { return '查询超时' }
    # Ignore the resolver header. Exit code 0 alone does not prove a DNS answer.
    $blocks = [regex]::Split($r.Text.Trim(), '\r?\n[ \t]*\r?\n')
    $answer = $blocks[$blocks.Length - 1]
    if (($blocks.Length -gt 1) -and ($answer -match '(?m)^[^\r\n\d]*(?:\d{1,3}\.){3}\d{1,3}[ \t]*\r?$')) {
        return '收到 IPv4 地址'
    }
    return "未确认 IPv4 答复（退出码 $($r.Code)）"
}

function Get-SystemDNS {
    try {
        $task = [Net.Dns]::GetHostAddressesAsync('www.baidu.com')
        if (-not $task.Wait(5000)) { return '查询超时' }
        $families = @($task.Result | ForEach-Object { $_.AddressFamily.ToString() })
        $types = @()
        if ($families -contains 'InterNetwork') { $types += 'IPv4' }
        if ($families -contains 'InterNetworkV6') { $types += 'IPv6' }
        if ($types.Count) { return '通过 ' + ($types -join ' / ') }
    } catch {}
    return '未取得地址'
}

function Get-WebResult {
    # -q ignores .curlrc. Discard headers, cookies and body. Record only numeric fields.
    $r = Run-Check 'curl.exe' '-q --noproxy "*" -sS -I -o NUL --connect-timeout 7 --max-time 10 -w "%{http_code}|%{time_namelookup}|%{time_connect}|%{time_appconnect}|%{time_total}" https://www.baidu.com/' 13
    $code = $r.Code
    $stats = ''
    $status = 0
    if ($r.Text.Trim() -match '^(\d{3})\|([0-9.,]+)\|([0-9.,]+)\|([0-9.,]+)\|([0-9.,]+)$') {
        $status = [int]$Matches[1]
        $stats = "累计用时（秒）  DNS $($Matches[2])  TCP $($Matches[3])  TLS $($Matches[4])  总计 $($Matches[5])"
    }
    $label = switch ($code) {
        0  { if ($status -ge 100) { "收到 HTTP $status" } else { '未确认 HTTP 状态' } }
        6  { '域名解析失败' }
        7  { '连接网站失败' }
        28 { '连接或响应超时' }
        35 { 'TLS 握手失败' }
        52 { '服务器未返回内容' }
        56 { '接收数据失败' }
        60 { '证书验证失败' }
        -1 { '未能启动系统 curl.exe' }
        -2 { '检测超时' }
        default { '请求失败' }
    }
    return @{ Code=$code; Status=$status; Label=$label; Stats=$stats }
}

Write-Host '云渡  |  Windows 热点检测' -ForegroundColor Cyan
Write-Host '检测当前连接，通常在 30 秒内完成。无需输入，完成后会打开报告。'
Write-Host '[1/4] 检查无线网卡和代理设置'
$localState = Get-LocalStatus
Write-Host '[2/4] 检查公网 IP 回包'
$pingText = Get-PingSummary (Run-Check 'ping.exe' '-4 -n 3 -w 1500 223.5.5.5' 9)
Write-Host '[3/4] 检查百度域名解析'
$lookupText = Get-LookupSummary (Run-Check 'nslookup.exe' '-timeout=2 -retry=1 -type=A www.baidu.com' 8)
$systemDNS = Get-SystemDNS
Write-Host '[4/4] 检查百度 HTTPS 连接'
$web = Get-WebResult

if ($web.Code -eq 0 -and $web.Status -ge 100) {
    $summary = '百度已返回 HTTPS 响应。若浏览器仍打不开，优先检查浏览器和系统代理。'
    if ($web.Status -ge 400) { $summary = '已连到百度，但服务器返回错误状态。当前链路能收到 HTTPS 响应。' }
} elseif ($web.Code -eq -1) {
    $summary = '未完成网页检测，请结合前两项判断。'
} elseif ($web.Code -eq 6 -or ($systemDNS -notlike '通过*' -and $lookupText -notlike '收到*')) {
    $summary = '域名解析异常。请先对比热点和普通 Wi-Fi 的 DNS 结果。'
} elseif ($web.Code -eq 35 -or $web.Code -eq 60) {
    $summary = '网页加密连接失败，请检查电脑时间及代理状态。'
} else {
    $summary = '本次无法确认百度可用。请检查热点共享、电脑代理和虚拟网卡。'
}
$lines = @(
    '云渡  |  Windows 热点检测  1.0'
    ('检测时间  ' + (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'))
    ''
    $summary
    ''
    ('无线网卡  ' + $localState.WiFi)
    ('手动代理  ' + $localState.Proxy + '    代理脚本  ' + $localState.PAC)
    ('虚拟网卡线索  ' + $localState.TUN)
    ''
    ('Ping 223.5.5.5  ' + $pingText)
    ('nslookup www.baidu.com  ' + $lookupText)
    ('Windows 系统解析  ' + $systemDNS)
    ('百度 HTTPS  ' + $web.Label + '（curl 代码 ' + $web.Code + '）')
    $web.Stats
    ''
    '检测仅针对电脑当前网络。HTTPS 忽略显式代理，仍可能经过 TUN。'
    '本次未检测 VPS。你可以直接把本报告发给我。'
)
$report = $lines -join [Environment]::NewLine
Write-Host $report
$fileName = 'Yundu-Hotspot-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '.txt'
$saved = $null
foreach ($folder in @([IO.Path]::GetDirectoryName($env:YD_SELF), [Environment]::GetFolderPath('DesktopDirectory'), [IO.Path]::GetTempPath())) {
    if (-not $folder) { continue }
    try {
        $path = [IO.Path]::Combine($folder, $fileName)
        [IO.File]::WriteAllText($path, $report, [Text.Encoding]::UTF8)
        $saved = $path
        break
    } catch {}
}
if (-not $saved) { Write-Host '无法保存文件，请复制上方报告。'; exit 3 }
Write-Host "已保存到 $saved"
try {
    Start-Process -FilePath ([IO.Path]::Combine($bin, 'notepad.exe')) -ArgumentList ('"' + $saved + '"') -ErrorAction Stop
} catch {
    Write-Host '请直接打开上面的报告文件。'
    exit 4
}
exit 0
