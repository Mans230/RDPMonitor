# Reuse the direct monitor's port, service account, firewall rule and isolated Python runtime.
param([ValidateSet("Stage","Switch","Rollback","Update")][string]$Mode = "Stage")
$ErrorActionPreference = 'Stop'
$self = Get-Process -Id $PID
$self.ProcessorAffinity = 1
$self.PriorityClass = 'BelowNormal'
$root = 'C:\ProgramData\RDPMonitorDirect'
$runtime = "$root\runtime"
$name = 'RDPMonitorDirect-Google'
$https = 'RDPMonitorDirect-HTTPS'
$publisher = 'RDPMonitorDirect-Publisher'
$packages = "$PSScriptRoot\.venv\Lib\site-packages"
$env:GOMAXPROCS = '1'

function New-MonitorAction([string]$command) {
    $scriptText = '$p=Get-Process -Id $PID; $p.ProcessorAffinity=1; $p.PriorityClass=''BelowNormal''; $env:GOMAXPROCS=''1''; ' + $command + '; exit $LASTEXITCODE'
    New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -WorkingDirectory $root -Argument ('-NoProfile -NonInteractive -WindowStyle Hidden -Command "' + $scriptText + '"')
}

function Set-MonitorFrontend([string]$file) {
    $action = New-MonitorAction "& '$root\caddy.exe' run --config $file --adapter caddyfile"
    Stop-ScheduledTask -TaskName $https
    Start-Sleep -Seconds 2
    Set-ScheduledTask -TaskName $https -Action $action | Out-Null
    Start-ScheduledTask -TaskName $https
    Start-Sleep -Seconds 3
    if ((Get-ScheduledTask -TaskName $https).State -ne 'Running') {throw 'HTTPS startup failed'}
}

if ($Mode -eq 'Update') {
    if ((Get-ScheduledTask -TaskName $https).Actions.Arguments -notmatch 'GoogleCaddyfile') {
        throw 'Only an existing Google monitor can be updated.'
    }
    if ((Get-Acl $root).Access | Where-Object { $_.IdentityReference.Value -eq 'BUILTIN\Users' }) {throw 'Restrict service directory permissions first'}
    $previous = Join-Path $root ("previous-" + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $previous | Out-Null
    foreach ($file in 'google_monitor.py','machines.py','fleet_health.py','fleet_view.py','app_watch.py','extra_readings.py','watch_recovery.py','vm_inventory.py','vm_history.py','vm_planner.py','vm_tools.py','fleet_insights.py','fleet_policy.py','fleet_team.py','incident_delivery.py','desktop_health.py','google_push.py','backup_evidence.py','windows.zip','GoogleCaddyfile') {
        if (Test-Path -LiteralPath "$root\$file") { Copy-Item -LiteralPath "$root\$file" -Destination $previous }
    }
    $routes = '@monitor path /google/challenge /google/login /google/overview /google/logout /google/machines /google/invite /google/windows.zip /google/start /google/status /google/claim /google/publish /google/unlink /google/health /google/ack /google/push /google/snooze /google/policy /google/team /google/tools /google/planner'
    $caddy = [IO.File]::ReadAllText("$root\GoogleCaddyfile") -replace '(?m)@monitor path [^\r\n]+',$routes -replace 'max_size 512','max_size 16384'
    [IO.File]::WriteAllText("$root\GoogleCaddyfile.next",$caddy,[Text.UTF8Encoding]::new($false))
    Push-Location $root
    try {
        & .\caddy.exe validate --config GoogleCaddyfile.next --adapter caddyfile
        if ($LASTEXITCODE) {throw 'Invalid monitoring routes'}
    } finally {Pop-Location}
    try {
        Copy-Item -LiteralPath "$PSScriptRoot\google_monitor.py","$PSScriptRoot\machines.py","$PSScriptRoot\fleet_health.py","$PSScriptRoot\fleet_view.py","$PSScriptRoot\app_watch.py","$PSScriptRoot\extra_readings.py","$PSScriptRoot\watch_recovery.py","$PSScriptRoot\vm_inventory.py","$PSScriptRoot\vm_history.py","$PSScriptRoot\vm_planner.py","$PSScriptRoot\vm_tools.py","$PSScriptRoot\fleet_insights.py","$PSScriptRoot\fleet_policy.py","$PSScriptRoot\fleet_team.py","$PSScriptRoot\incident_delivery.py","$PSScriptRoot\desktop_health.py","$PSScriptRoot\google_push.py","$PSScriptRoot\backup_evidence.py","$PSScriptRoot\.local\windows.zip" -Destination $root -Force
        Copy-Item -LiteralPath "$root\GoogleCaddyfile.next" -Destination "$root\GoogleCaddyfile" -Force
        Stop-ScheduledTask -TaskName $name
        Start-Sleep -Seconds 2
        Start-ScheduledTask -TaskName $name
        Set-MonitorFrontend GoogleCaddyfile
        & "$runtime\python.exe" -B "$PSScriptRoot\check_google.py"
        if ($LASTEXITCODE) {throw 'Endpoint verification failed'}
    } catch {
        Get-ChildItem -LiteralPath $previous -File | Copy-Item -Destination $root -Force
        Stop-ScheduledTask -TaskName $name
        Start-Sleep -Seconds 2
        Start-ScheduledTask -TaskName $name
        Set-MonitorFrontend GoogleCaddyfile
        throw
    }
} elseif ($Mode -eq 'Stage') {
    if (!(Test-Path "$root\google.json")) {throw 'Run google_setup.py first'}
    if ((Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue)) {throw 'Already staged'}
    if ((Get-Acl $root).Access | Where-Object { $_.IdentityReference.Value -eq 'BUILTIN\Users' }) {throw 'Restrict service directory permissions first'}
    Push-Location $root
    try {
        & .\caddy.exe validate --config GoogleCaddyfile --adapter caddyfile
        if ($LASTEXITCODE) {throw 'Invalid Google proxy configuration'}
    } finally {Pop-Location}
    New-Item -ItemType Directory -Force "$root\sessions" | Out-Null
    icacls "$root\sessions" /grant:r '*S-1-5-19:(OI)(CI)M'
    if ($LASTEXITCODE) {throw 'Could not set session directory permissions'}
    foreach ($module in 'blinker','cachecontrol','certifi','charset_normalizer','click','flask','google','idna','itsdangerous','jinja2','markupsafe','msgpack','pyasn1','pyasn1_modules','requests','urllib3','waitress','werkzeug') {
        Copy-Item -LiteralPath "$packages\$module" -Destination "$runtime\Lib" -Recurse -Force
    }
    Get-ChildItem -LiteralPath $packages -Filter '*.dist-info' -Directory |
        Where-Object { $_.Name -match '^(cachecontrol|google_auth|flask|requests|werkzeug|click|waitress|certifi)-' } |
        Copy-Item -Destination "$runtime\Lib" -Recurse -Force
    Copy-Item -LiteralPath "$PSScriptRoot\google_monitor.py","$PSScriptRoot\machines.py","$PSScriptRoot\fleet_health.py","$PSScriptRoot\fleet_view.py","$PSScriptRoot\app_watch.py","$PSScriptRoot\extra_readings.py","$PSScriptRoot\watch_recovery.py","$PSScriptRoot\vm_inventory.py","$PSScriptRoot\vm_history.py","$PSScriptRoot\vm_planner.py","$PSScriptRoot\vm_tools.py","$PSScriptRoot\fleet_insights.py","$PSScriptRoot\fleet_policy.py","$PSScriptRoot\fleet_team.py","$PSScriptRoot\incident_delivery.py","$PSScriptRoot\desktop_health.py","$PSScriptRoot\google_push.py","$PSScriptRoot\backup_evidence.py","$PSScriptRoot\.local\windows.zip" -Destination $root -Force
    & "$runtime\python.exe" -B -c "import google_monitor as m; print(m.__file__); m.Sampler().sample()"
    if ($LASTEXITCODE) {throw 'Google runtime failed validation'}
    $principal = New-ScheduledTaskPrincipal -UserId 'S-1-5-19' -LogonType ServiceAccount -RunLevel Limited
    $settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 100 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew -StartWhenAvailable -Priority 7
    $action = New-MonitorAction "& '$runtime\python.exe' -B '$root\google_monitor.py'"
    Register-ScheduledTask -TaskName $name -Action $action -Principal $principal -Trigger (New-ScheduledTaskTrigger -AtStartup) -Settings $settings | Out-Null
    Start-ScheduledTask -TaskName $name
    Start-Sleep -Seconds 6
    if ((Get-ScheduledTask -TaskName $name).State -ne 'Running') {throw 'Google service startup failed'}
} elseif ($Mode -eq 'Switch') {
    if ((Get-ScheduledTask -TaskName $name).State -ne 'Running') {throw 'Google service unavailable'}
    try {
        Set-MonitorFrontend GoogleCaddyfile
        & "$runtime\python.exe" -B "$PSScriptRoot\check_google.py"
        if ($LASTEXITCODE) {throw 'Google endpoint validation failed'}
    } catch {
        Set-MonitorFrontend Caddyfile
        throw
    }
    Disable-ScheduledTask -TaskName $publisher | Out-Null
    Stop-ScheduledTask -TaskName $publisher
} else {
    Enable-ScheduledTask -TaskName $publisher | Out-Null
    Start-ScheduledTask -TaskName $publisher
    Set-MonitorFrontend Caddyfile
}
