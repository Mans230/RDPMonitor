$ErrorActionPreference='Stop'
$self=Get-Process -Id $PID
$self.ProcessorAffinity=1
$self.PriorityClass='BelowNormal'
$root='C:\ProgramData\RDPMonitorDirect'
$python="$env:LOCALAPPDATA\Programs\Python\Python314"
$packages="$PSScriptRoot\.venv\Lib\site-packages"
if (!(Test-Path "$root\phone.der") -or !(Test-Path "$root\Caddyfile")) {throw 'Provision the approved device first.'}
if (Get-ScheduledTask -TaskName 'RDPMonitorDirect-*' -ErrorAction SilentlyContinue) {throw 'Direct tasks already exist.'}
$runtime="$root\runtime"
New-Item -ItemType Directory -Force "$runtime\Lib" | Out-Null
Copy-Item "$python\python.exe","$python\*.dll","$python\LICENSE.txt" -Destination $runtime
Copy-Item "$python\DLLs" -Destination $runtime -Recurse -Force
Get-ChildItem "$python\Lib" | Where-Object { $_.Name -notin 'site-packages','ensurepip','test','idlelib','tkinter','__pycache__' } | Copy-Item -Destination "$runtime\Lib" -Recurse -Force
Copy-Item "$packages\psutil","$packages\cryptography","$packages\_cffi_backend*.pyd","$packages\cffi" -Destination "$runtime\Lib" -Recurse -Force
Copy-Item "$PSScriptRoot\telemetry.py","$PSScriptRoot\direct_publish.py" -Destination $root -Force
'Lib','DLLs','..' | Set-Content "$runtime\python314._pth" -Encoding ASCII
& "$runtime\python.exe" -B -c "import telemetry, direct_publish, psutil"
if ($LASTEXITCODE) {throw 'Isolated runtime failed validation'}
$principal=New-ScheduledTaskPrincipal -UserId 'S-1-5-19' -LogonType ServiceAccount -RunLevel Limited
$settings=New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 100 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew -StartWhenAvailable -Priority 7
$boot=New-ScheduledTaskTrigger -AtStartup
foreach ($component in 'Publisher','HTTPS') {
    $taskName="RDPMonitorDirect-$component"
    if ($component -eq 'Publisher') {
        $command="& '$runtime\python.exe' -B '$root\direct_publish.py'"
    } else {
        $command="& '$root\caddy.exe' run --config Caddyfile"
    }
    $scriptText='$p=Get-Process -Id $PID; $p.ProcessorAffinity=1; $p.PriorityClass=''BelowNormal''; $env:GOMAXPROCS=''1''; ' + $command + '; exit $LASTEXITCODE'
    $action=New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -WorkingDirectory $root -Argument ('-NoProfile -NonInteractive -WindowStyle Hidden -Command "' + $scriptText + '"')
    Register-ScheduledTask -TaskName $taskName -Action $action -Principal $principal -Trigger $boot -Settings $settings | Out-Null
    Start-ScheduledTask -TaskName $taskName
}