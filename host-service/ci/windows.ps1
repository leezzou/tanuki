# SPDX-License-Identifier: GPL-3.0-or-later
# 仅用于 GitHub 托管的 Windows 临时虚拟机。普通电脑不应执行本入口。
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
if (-not $IsWindows -or $env:GITHUB_ACTIONS -ne 'true' -or
    $env:DOUYA_RUNNER -ne 'github-hosted' -or $env:RUNNER_OS -ne 'Windows' -or
    $env:DOUYA_IMAGE -ne 'windows-2025' -or $args.Count -ne 0) {
    throw 'This job requires the designated hosted Windows runner.'
}

$account = $null
$secret = $null
$created = $null
$child = $null
$pty = $env:DOUYA_SUITE -eq 'terminal'
if ($env:DOUYA_SUITE -and $env:DOUYA_SUITE -notin @('terminal','codex')) { throw 'Unknown suite' }
$stage = 'bootstrap'
$status = 1
try {
    $source = [IO.Path]::GetFullPath((Join-Path $env:GITHUB_WORKSPACE 'host-service'))
    $node = (Get-Command node.exe -CommandType Application | Select-Object -First 1).Source
    $cache = [IO.Path]::GetFullPath((Join-Path $env:RUNNER_TOOL_CACHE 'node')) + '\'
    if (-not $node.StartsWith($cache, [StringComparison]::OrdinalIgnoreCase)) { throw 'node' }
    $win = [Environment]::GetFolderPath([Environment+SpecialFolder]::Windows)
    $drive = [IO.Path]::GetPathRoot($win)
    $id = [Guid]::NewGuid().ToString('N').Substring(0, 14)

    # 凭据在内存中生成并直接交给本地系统。没有命令行明文、已有账户或交互式登录。
    $stage = 'temporary standard user'
    $secret = [Security.SecureString]::new()
    $sets = @('ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz', '0123456789', '!@$%+-_')
    for ($i = 0; $i -lt 36; $i++) {
        $alphabet = $sets[$i % $sets.Count]
        $index = [Security.Cryptography.RandomNumberGenerator]::GetInt32($alphabet.Length)
        $secret.AppendChar($alphabet[$index])
    }
    $secret.MakeReadOnly()
    $expires = (Get-Date).AddHours(1)
    $account = New-LocalUser -Name "dy$id" -Password $secret -AccountExpires $expires
    try {
        Add-LocalGroupMember -SID ([Security.Principal.SecurityIdentifier]::new('S-1-5-32-545')) -Member $account
    } catch {
        if ($_.FullyQualifiedErrorId -notlike 'MemberExists,*') { throw }
    }

    $stage = 'private staging'
    $created = (New-Item -ItemType Directory -Path (Join-Path $drive "dy-$id")).FullName
    $acl = Get-Acl -LiteralPath $created
    $acl.SetAccessRuleProtection($true, $false)
    foreach ($sid in @('S-1-5-18', 'S-1-5-32-544')) {
        $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
            [Security.Principal.SecurityIdentifier]::new($sid), 'FullControl',
            'ContainerInherit,ObjectInherit', 'None', 'Allow'))
    }
    $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
        $account.SID, 'ReadAndExecute', 'ContainerInherit,ObjectInherit', 'None', 'Allow'))
    Set-Acl -LiteralPath $created -AclObject $acl
    $temp = (New-Item -ItemType Directory -Path (Join-Path $created 'tmp')).FullName
    $write = Get-Acl -LiteralPath $temp
    $write.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
        $account.SID, 'Modify', 'ContainerInherit,ObjectInherit', 'None', 'Allow'))
    Set-Acl -LiteralPath $temp -AclObject $write
    # 标准用户只需要下列源码和自己的临时目录，不交付仓库配置、工作流环境或下载缓存。
    foreach ($dir in @('', 'ci', 'test')) {
        $sub = if ($dir) { Join-Path $source $dir } else { $source }
        if ((Get-Item -LiteralPath $sub).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'source' }
        if ($dir) { New-Item -ItemType Directory -Path (Join-Path $created $dir) | Out-Null }
    }
    $files = @('adapters.cjs', 'sessions.cjs', 'session-store.cjs', 'identity.cjs', 'protocol.cjs',
        'native-assistants.cjs', 'opencode-assistant.cjs', 'gemini-assistant.cjs', 'key-store.cjs', 'key-menu.cjs', 'qwen-approval.json',
        'access.cjs', 'service.cjs', 'lan-presence.cjs', 'desktop-update.cjs', 'first-connect.cjs', 'ci\platform.cjs', 'files.cjs', 'maintenance.cjs',
        'terminal.cjs', 'terminal-runtime.cjs', 'host.cjs', 'startup-profile.cjs', 'terminal-ui.cjs', 'terminal-install.cjs', 'maintenance-ui.cjs')
    if ($pty) {
        $files += @('ci\pty.cjs',
            'test\terminal.test.cjs', 'test\terminal-wire.test.cjs', 'test\terminal-install.test.cjs')
    } else {
        $files += @('test\adapters.test.cjs', 'test\discovery.test.cjs', 'test\synthetic.cjs',
            'test\sessions.test.cjs', 'test\service.test.cjs', 'test\lan-presence.test.cjs', 'test\desktop-update.test.cjs', 'test\first-connect.test.cjs')
    }
    foreach ($file in $files) {
        $src = Get-Item -LiteralPath (Join-Path $source $file)
        if ($src.PSIsContainer -or ($src.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw 'file' }
        if ($src.Length -gt 1MB) { throw 'size' }
        [IO.File]::WriteAllBytes((Join-Path $created $file), [IO.File]::ReadAllBytes($src.FullName))
    }

    $stage = 'standard user process'
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $node
    $info.ArgumentList.Add((Join-Path $created 'ci\platform.cjs'))
    if ($pty) { $info.ArgumentList.Add('--pty') }
    $info.WorkingDirectory = $created
    $info.UserName = $account.Name
    $info.Domain = [Environment]::MachineName
    $info.Password = $secret
    $info.UseShellExecute = $false
    $info.LoadUserProfile = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.Environment.Clear()
    $info.Environment['SystemRoot'] = $win
    $info.Environment['WINDIR'] = $win
    $info.Environment['Path'] = (Join-Path $win 'System32') + ';' + $win
    $info.Environment['ComSpec'] = Join-Path $win 'System32\cmd.exe'
    foreach ($key in @('TMP', 'TEMP', 'USERPROFILE', 'HOME', 'APPDATA', 'LOCALAPPDATA')) {
        $info.Environment[$key] = $temp
    }
    $child = [Diagnostics.Process]::Start($info)
    # 不转发任意原始输出。测试入口按阶段给出固定退出码。
    $stdout = $child.StandardOutput.BaseStream.CopyToAsync([IO.Stream]::Null)
    $stderr = $child.StandardError.ReadToEndAsync()
    if (-not $child.WaitForExit(960000)) {
        $stage = 'timeout'
        $child.Kill($true)
        $child.WaitForExit(15000) | Out-Null
        throw 'timeout'
    }
    $names = @('Node or SQLite', 'standard user', 'private directory', 'npm installation',
        'package layout', 'CLI discovery', 'adapter tests', 'real Codex coverage',
        'session tests', 'host service tests', 'cleanup', 'native turns', 'native permissions',
        'native interrupt', 'native discovery', 'engine resume', 'npm timeout',
        'service pairing', 'service parallel hosts', 'service console', 'service TLS', 'service file access', 'service policy', 'service timeout', 'service display name',
        'Windows identity generation', 'TLS context', 'HTTPS peer verification',
        'PTY test installation', 'native PTY', 'PTY HTTPS approval', 'PTY installer tests', 'synthetic nearby announcements', 'synthetic desktop updates', 'synthetic first connection')
    $code = $child.ExitCode
    if ($code -eq 0) {
        $status = 0
    } elseif ($code -ge 20 -and $code -lt (20 + $names.Count)) {
        $stage = $names[$code - 20]
        # 只接受平台脚本预定义的文件名、用例编号、行号和错误分类。丢弃其他所有文本。
        if ($stderr.Wait(3000)) {
            $allowed = '(?m)^Service checks [1-4,]{1,8} at (?:(?:identity|service(?:\.test)?|host|access|sessions|protocol|session-store):[0-9]{1,4},?){0,12} kinds [0-9,]{0,72} HTTP [0-9,]{0,32}\r?$'
            $row = [regex]::Match($stderr.Result, $allowed)
            if ($row.Success) { Write-Host $row.Value.Trim() }
        }
    }
} catch {
    $status = 1
} finally {
    if ($null -ne $child) { $child.Dispose() }
    if ($null -ne $secret) { $secret.Dispose() }
    if ($null -ne $account) {
        try { Remove-LocalUser -SID $account.SID }
        catch { $status = 1; $stage = 'temporary user cleanup' }
    }
    if ($null -ne $created) {
        try { Remove-Item -LiteralPath $created -Recurse -Force }
        catch { $status = 1; $stage = 'temporary directory cleanup' }
    }
}
if ($status -ne 0) {
    Write-Host "Host platform failed at $stage"
    exit 1
}
if ($pty) {
    Write-Host 'Native ConPTY and HTTPS approval passed as a standard user.'
} else {
    Write-Host 'Codex discovery, native loopback, sessions and host service passed as a standard user.'
}
