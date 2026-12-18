# A spawned-process startup benchmark. Windows PowerShell 5.1 or later.
[CmdletBinding()]
param(
    [string]$Launcher,
    [ValidateRange(1, 30)][int]$Runs = 10,
    [ValidateRange(5, 180)][int]$TimeoutSeconds = 30
)

$ErrorActionPreference = 'Stop'
# Windows PowerShell doesn't know the script's folder yet while it fills in parameter defaults.
if (-not $Launcher) { $Launcher = Join-Path $PSScriptRoot 'Start-ThystTV.cmd' }
if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
    throw 'This script needs Windows and the extracted Windows preview.'
}
$launcherPath = (Resolve-Path -LiteralPath $Launcher).Path
if ((Split-Path -Leaf $launcherPath) -ine 'Start-ThystTV.cmd' -or
    -not (Test-Path -LiteralPath $launcherPath -PathType Leaf)) {
    throw 'Select an extracted Start-ThystTV.cmd file.'
}

# No dynamic command interpolation: choose its folder, invoke only the fixed launcher name.
$info = New-Object System.Diagnostics.ProcessStartInfo
$info.FileName = Join-Path ([Environment]::SystemDirectory) 'cmd.exe'
$info.Arguments = '/d /c .\Start-ThystTV.cmd'
$info.WorkingDirectory = Split-Path -Parent $launcherPath
$info.UseShellExecute = $false
$info.CreateNoWindow = $true
$info.RedirectStandardInput = $true
$info.RedirectStandardOutput = $true
$info.EnvironmentVariables['THYSTTV_PERF'] = '1'
$info.EnvironmentVariables['THYSTTV_PERF_AUTO_CLOSE'] = '1'

$measurements = @()
for ($i = 1; $i -le $Runs; $i++) {
    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $info
    $clock = [Diagnostics.Stopwatch]::StartNew()
    $sawPaint = $false
    try {
        if (-not $proc.Start()) { throw 'Launcher did not start.' }
        $proc.StandardInput.Close()
        do {
            $remaining = ($TimeoutSeconds * 1000) - $clock.ElapsedMilliseconds
            if ($remaining -le 0) { break }
            $read = $proc.StandardOutput.ReadLineAsync()
            if (-not $read.Wait([int]$remaining)) { break }
            $line = $read.Result
            if ($null -eq $line) { break }
            if ($line -match '^\[thysttv-perf\] v=1 event=first_paint elapsed_ms=(\d+) uptime_ms=(\d+)$') {
                $launcherElapsed = $clock.ElapsedMilliseconds
                $measurements += [pscustomobject]@{
                    Run = $i
                    LauncherToMarkerMs = $launcherElapsed
                    MainToComposeDrawMs = [long]$Matches[1]
                    JvmUptimeAtDrawMs = [long]$Matches[2]
                }
                $sawPaint = $true
            }
        } until ($sawPaint)
        $clock.Stop()
        if (-not $sawPaint) {
            throw "Run $i did not emit first paint within ${TimeoutSeconds}s. Close any benchmark window before retrying."
        }
        # The app normally closes via its own lifecycle. Drain remaining stdout without retaining it.
        $proc.StandardOutput.BaseStream.CopyToAsync([System.IO.Stream]::Null) | Out-Null
        if (-not $proc.WaitForExit(10000)) {
            throw "Run $i drew a frame but did not close. Close the benchmark window before retrying."
        }
        if ($proc.ExitCode -ne 0) { throw "Run $i exited with code $($proc.ExitCode)." }
    } finally {
        $proc.Dispose()
    }
    if ($i -lt $Runs) { Start-Sleep -Milliseconds 750 }
}

Write-Host "First fresh-process launch: $($measurements[0].LauncherToMarkerMs) ms (launcher to marker)"
if ($Runs -gt 1) {
    $next = @($measurements | Select-Object -Skip 1 -ExpandProperty LauncherToMarkerMs | Sort-Object)
    $middle = [int][Math]::Floor($next.Count / 2)
    $median = if ($next.Count % 2 -eq 1) { $next[$middle] } else { ($next[$middle - 1] + $next[$middle]) / 2.0 }
    $p90 = $next[[int][Math]::Ceiling($next.Count * 0.9) - 1]
    Write-Host "Subsequent fresh processes, n=$($next.Count): median $median ms; p90 $p90 ms (launcher to marker)"
}
$measurements
