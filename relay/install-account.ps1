param([string]$Ticket, [switch]$Remove)
$ErrorActionPreference = 'Stop'
$self = Get-Process -Id $PID
$self.ProcessorAffinity = 1
$self.PriorityClass = 'BelowNormal'
$task = 'RDPMonitor-GoogleAccount'
$root = Join-Path $env:ProgramFiles 'RDPMonitor Account'
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
if (!(New-Object Security.Principal.WindowsPrincipal($identity)).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run this installer as an administrator.'
}

# Real scheduler operations. Replaced as a group in the isolated loopback check.
function Test-MonitorHost {
    return [bool](Get-ScheduledTask -TaskName 'RDPMonitorDirect-Google' -ErrorAction SilentlyContinue)
}
function Stop-AccountTask {
    param([switch]$Unregister)
    $existing = Get-ScheduledTask -TaskName $task -TaskPath '\' -ErrorAction SilentlyContinue
    if ($existing) {
        Stop-ScheduledTask -InputObject $existing
        for ($i = 0; $i -lt 20; $i++) {
            if (!(Test-AccountRunning)) {break}
            Start-Sleep -Milliseconds 250
        }
        if (Test-AccountRunning) {throw 'The previous publisher is still running. Retry in a moment.'}
        if ($Unregister) {Unregister-ScheduledTask -InputObject $existing -Confirm:$false}
    }
}
function Test-AccountRunning {
    return (Get-ScheduledTask -TaskName $task -TaskPath '\' -ErrorAction SilentlyContinue).State -eq 'Running'
}
function Start-AccountTask {
    Register-ScheduledTask -TaskName $task -Action $action -Principal $principal -Trigger (New-ScheduledTaskTrigger -AtStartup) -Settings $settings -Force | Out-Null
    Start-ScheduledTask -TaskName $task -TaskPath '\'
}
# End scheduler operations.

if (!$Remove) {
    if (Test-MonitorHost) {
        Write-Output 'This VM is already linked on the Google monitoring host. Open My VMs on Android.'
        return
    }
    if ($Ticket -cnotmatch '^[A-Za-z0-9_-]{43}$') {throw 'Copy the full command from Add a VM.'}
    if (!(Test-Path -LiteralPath "$PSScriptRoot\runtime\python.exe")) {
        throw 'Extract the complete Windows account package first.'
    }
}
if (!(Test-Path -LiteralPath $root)) {
    New-Item -ItemType Directory -Path $root | Out-Null
}
if ((Get-Item -LiteralPath $root -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
    throw 'Unexpected installation directory'
}
icacls $root /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-19:(OI)(CI)RX' | Out-Null
if ($LASTEXITCODE) {throw 'Could not protect account directory'}
foreach ($file in Get-ChildItem -LiteralPath $root -Force) {
    if ($file.Attributes -band [IO.FileAttributes]::ReparsePoint) {throw 'Unexpected link in installation directory'}
}
try {
    $lock = [IO.File]::Open("$root\setup.lock", 'OpenOrCreate', 'ReadWrite', 'None')
} catch {
    throw 'Could not lock the installation directory. Close any other setup window and retry.'
}
$stage = $null
$ready = "$root\publication.ready"
try {
    $hasCredential = (Test-Path -LiteralPath "$root\publisher.dat") -or (Test-Path -LiteralPath "$root\publisher.pending")
    if ($Remove) {
        if ($hasCredential) {
            & "$root\runtime\python.exe" -B "$root\windows_account.py" --unlink
            if ($LASTEXITCODE) {throw 'Could not unlink this VM. Check your connection and retry.'}
        }
        Stop-AccountTask -Unregister
        Write-Output 'Disconnected from the Google account. Publishing stopped.'
        return
    }

    $stage = (New-Item -ItemType Directory -Path (Join-Path $root ([guid]::NewGuid()))).FullName
    Copy-Item -LiteralPath "$PSScriptRoot\runtime" -Destination $stage -Recurse
    Copy-Item -LiteralPath "$PSScriptRoot\windows_account.py","$PSScriptRoot\endpoint.json","$PSScriptRoot\install-account.ps1" -Destination $stage
    if ($hasCredential) {
        # Never send an existing credential to a different endpoint, even during repair.
        $old = Get-Content -LiteralPath "$root\endpoint.json" -Raw | ConvertFrom-Json
        $new = Get-Content -LiteralPath "$stage\endpoint.json" -Raw | ConvertFrom-Json
        if (!$old.cert -or !$old.origin -or $old.cert -cne $new.cert -or $old.origin -cne $new.origin) {
            throw 'The saved monitor differs from this package. Disconnect from the original monitor first.'
        }
    } else {
        Copy-Item -LiteralPath "$stage\endpoint.json" -Destination $root -Force
    }
    Write-Output 'RDPMonitor will send the computer name and performance metrics. Press Ctrl+C to cancel.'
    & "$stage\runtime\python.exe" -u -B "$stage\windows_account.py" --link $Ticket $root
    if ($LASTEXITCODE -or !(Test-Path -LiteralPath "$root\publisher.dat")) {throw 'Account setup did not finish.'}

    # Keep a working publisher alive until the verified replacement has authenticated.
    $runtime = "$root\runtime"
    $action = New-ScheduledTaskAction -Execute "$runtime\python.exe" -Argument '-B windows_account.py --publish' -WorkingDirectory $root
    $principal = New-ScheduledTaskPrincipal -UserId 'S-1-5-19' -LogonType ServiceAccount -RunLevel Limited
    $settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 100 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew -StartWhenAvailable -Priority 7
    $repair = Test-Path -LiteralPath $runtime
    $wasRunning = $repair -and (Test-AccountRunning)
    $scripts = 'windows_account.py','install-account.ps1'
    foreach ($scriptName in $scripts) {
        if (Test-Path -LiteralPath "$root\$scriptName") {
            Copy-Item -LiteralPath "$root\$scriptName" -Destination "$stage\$scriptName.old"
        }
    }
    Stop-AccountTask
    try {
        if ($repair) {[IO.Directory]::Move($runtime, "$stage\previous")}
        [IO.Directory]::Move("$stage\runtime", $runtime)
        Copy-Item -LiteralPath "$stage\windows_account.py","$stage\install-account.ps1" -Destination $root -Force
        # Give LocalService write access to this empty signal file only.
        [IO.File]::WriteAllText($ready, '')
        icacls $ready /grant:r '*S-1-5-19:W' | Out-Null
        if ($LASTEXITCODE) {throw 'Could not prepare the publisher readiness check'}
        Start-AccountTask
        for ($i = 0; $i -lt 60; $i++) {
            Start-Sleep -Milliseconds 500
            if ((Get-Item -LiteralPath $ready).Length -eq 2 -and (Test-AccountRunning)) {
                Write-Output 'RDPMonitor is linked and publishing. Open My VMs on Android.'
                return
            }
        }
        throw 'The monitor did not confirm a reading. Check the VM clock and network, then retry with a new command. Your connection is saved.'
    } catch {
        if ($repair) {
            try {
                if (Test-Path -LiteralPath "$stage\previous") {
                    Stop-AccountTask
                    if (Test-Path -LiteralPath $runtime) {[IO.Directory]::Move($runtime, "$stage\failed")}
                    [IO.Directory]::Move("$stage\previous", $runtime)
                    foreach ($scriptName in $scripts) {
                        if (Test-Path -LiteralPath "$stage\$scriptName.old") {
                            Copy-Item -LiteralPath "$stage\$scriptName.old" -Destination "$root\$scriptName" -Force
                        } elseif (Test-Path -LiteralPath "$root\$scriptName") {
                            Remove-Item -LiteralPath "$root\$scriptName"
                        }
                    }
                }
                if ($wasRunning) {Start-AccountTask}
            } catch {
                $saved = $stage
                $stage = $null
                throw "Publisher rollback failed. Recovery files kept at $saved. $_"
            }
        }
        throw
    }
} finally {
    try {
        if (Test-Path -LiteralPath $ready) {Remove-Item -LiteralPath $ready -Force}
        if ($stage) {Remove-Item -LiteralPath $stage -Recurse -Force}
    } finally {
        $lock.Dispose()
    }
}
