# Run after both app revisions have been built. Save each runtime classes.jar before rebuilding.
param(
    [Parameter(Mandatory=$true)][string]$BeforeJar,
    [Parameter(Mandatory=$true)][string]$AfterJar,
    [Parameter(Mandatory=$true)][string]$OutputDirectory,
    [string]$GradleHome = "$HOME\.gradle"
)
$ErrorActionPreference = 'Stop'
$self = Get-Process -Id $PID
$self.ProcessorAffinity = 1
$self.PriorityClass = 'BelowNormal'
$java = Join-Path $env:JAVA_HOME 'bin\java.exe'
$javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'
$required = @('kotlin-stdlib-2.3.10', 'kotlinx-coroutines-core-jvm-1.10.2',
    'kotlinx-serialization-core-jvm-1.9.0', 'kotlinx-serialization-json-jvm-1.9.0')
$libs = Get-ChildItem "$GradleHome\caches\modules-2\files-2.1" -File -Recurse -Filter '*.jar' |
    Where-Object { $_.BaseName -in $required } | Select-Object -ExpandProperty FullName
if ($libs.Count -ne $required.Count) {throw 'Expected Kotlin runtime dependencies in the Gradle cache.'}
$out = (New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
$jars = @{before=(Resolve-Path $BeforeJar).Path; after=(Resolve-Path $AfterJar).Path}
& $javac '-J-XX:ActiveProcessorCount=1' -proc:none -cp "$($jars.before);$($libs -join ';')" -d $out "$PSScriptRoot\MonitorBench.java"
if ($LASTEXITCODE) {throw 'Benchmark did not compile.'}
$all = foreach ($pass in 1..3) {
    $order = if ($pass % 2) { 'before','after' } else { 'after','before' }
    foreach ($revision in $order) {
        $cp = "$out;$($jars[$revision]);$($libs -join ';')"
        $data = & $java '-XX:ActiveProcessorCount=1' '-XX:+UseSerialGC' -Xms192m -Xmx192m -cp $cp MonitorBench $revision
        if ($LASTEXITCODE -or $data.Count -ne 156) {throw "Incomplete $revision measurement."}
        $data | ConvertFrom-Csv | Select-Object @{Name='version';Expression={$revision}},@{Name='pass';Expression={$pass}},*
    }
}
$all | Export-Csv -Encoding UTF8 -NoTypeInformation -Path "$out\monitor.csv"
$all | Group-Object version,case | ForEach-Object {
    $values = $_.Group | ForEach-Object { [double]$_.us } | Sort-Object
    [pscustomobject]@{
        Measurement=$_.Name
        MedianUs=$values[46]
        P95Us=$values[88]
        Bytes=$_.Group[0].bytes
        Gzip=$_.Group[0].gzip
    }
}
