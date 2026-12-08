#Requires -Version 5.1
<#
.SYNOPSIS
  R17 background-survival harness for the API 29 baseline device.

.DESCRIPTION
  Measures whether the app process, the ExecutionForegroundService and the
  libcrush.so engine child survive five background actions on the only device
  this project has (Redmi Note 7 Pro, API 29, serial bbf8ca69):

    screen-off  input keyevent KEYCODE_POWER
    home        input keyevent KEYCODE_HOME
    doze        dumpsys deviceidle force-idle  (unforced after the last snapshot)
    kill        KEYCODE_HOME, then am kill com.crush.mobile
    force-stop  am force-stop com.crush.mobile  (the control; death is expected)

  Per case: a T0 snapshot, the action, a T+30 snapshot and a T+min(WaitSeconds,
  180) snapshot. Each snapshot captures ps, the service dump, notifications,
  power/wake-lock state, oom_score_adj, deviceidle, filtered logcat, the last
  80 lines of files/app.log and a screencap. A per-case MANIFEST.md records the
  observations and one verdict from PASS / FAIL / NOT-PERFORMED /
  CONTROL-DIED-AS-EXPECTED.

  LMK is NOT-PERFORMED and is printed as such. API 30+ requires the deliberate
  -AllowApi30Plus switch; the summary records the actual device API and makes no
  API 34/35-only claim. There is no LMK mechanism in this harness (a memory trim
  is not LMK).

  The harness never reads credential files. Captured text is masked with
  [A-Za-z0-9_\-]{25,} -> [redacted] before anything is written.

  Start a run that lasts longer than -WaitSeconds (for example a bash tool
  call with `sleep 600`). A short run can finish inside the window and stop
  the service by design; that is recorded as FAIL with the app.log/notification
  evidence, not silently converted into a pass.

.PARAMETER Case
  screen-off, home, doze, kill, force-stop, or all (default).

.PARAMETER Serial
  adb serial. Default bbf8ca69.

.PARAMETER WaitSeconds
  Final snapshot offset. Capped at 180 s by the measurement contract.

.PARAMETER OutDir
  Evidence directory. Default docs/evidence/2026-12-08-r17.

.PARAMETER AllowApi30Plus
  Permit a deliberate API 30+ run (e.g. the Samsung M21). Off by default: the
  project's baseline verdicts are API 29.

.EXAMPLE
  powershell -File tools/r17-background.ps1

.EXAMPLE
  powershell -File tools/r17-background.ps1 -Case screen-off -WaitSeconds 120

.NOTES
  Requires a debug build: files/app.log is read with `run-as com.crush.mobile`.
  An API 30+ serial is refused unless -AllowApi30Plus is passed deliberately.
  The mandated 25+ character mask is deliberately blunt: long identifiers,
  including the service class name, can appear as [redacted] in evidence.
#>
[CmdletBinding()]
param(
    [ValidateSet('screen-off', 'home', 'doze', 'kill', 'force-stop', 'all')]
    [string]$Case = 'all',

    [string]$Serial = 'bbf8ca69',

    [ValidateRange(10, 3600)]
    [int]$WaitSeconds = 180,

    [string]$OutDir = 'docs/evidence/2026-12-08-r17',

    # Deliberate API 30+ run (e.g. the Samsung M21). Required because the
    # API 29 verdicts are the project's baseline; a non-29 device must be an
    # explicit choice, and the summary records the actual API.
    [switch]$AllowApi30Plus,

    # Capture one snapshot with no action and exit. Used to validate the
    # device-capture path without touching the screen or the run.
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'

$PKG          = 'com.crush.mobile'
$SERVICE      = 'ExecutionForegroundService'
$NOTIF_ID     = 4127
$CHANNEL      = 'crush_background_runs'
$WAKE_TAG     = 'crush:background-run'
$MASK_PATTERN = '[A-Za-z0-9_\-]{25,}'
$FINAL_CAP    = 180

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Resolve-Adb {
    $candidate = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
    if (Test-Path -LiteralPath $candidate) { return $candidate }
    $cmd = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue
    if ($null -ne $cmd) { return $cmd.Source }
    throw "adb was not found at '$candidate' and is not on PATH. Install Android platform-tools or fix LOCALAPPDATA."
}

$adb = Resolve-Adb

function Protect-Text {
    param([string]$Text)
    if ($null -eq $Text) { return '' }
    return [regex]::Replace($Text, $MASK_PATTERN, '[redacted]')
}

function Write-TextFile {
    param([string]$Path, [string]$Text)
    $full = [System.IO.Path]::GetFullPath($Path)
    $dir = Split-Path -Parent $full
    if (-not (Test-Path -LiteralPath $dir)) {
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
    }
    [System.IO.File]::WriteAllText($full, (Protect-Text $Text) + "`n", $utf8)
}

function Invoke-Adb {
    param([Parameter(Mandatory = $true)][string[]]$AdbArgs)
    # PowerShell 5.1 promotes native stderr to a terminating error when
    # $ErrorActionPreference is Stop. adb routinely writes harmless lines to
    # stderr (e.g. a denied /proc read), so native output is collected under
    # Continue and the exit code is the authority.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $adb -s $Serial @AdbArgs 2>&1
        $code = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previous
    }
    [pscustomobject]@{
        Text    = ($out | Out-String)
        Code    = $code
        Command = ('adb -s ' + $Serial + ' ' + ($AdbArgs -join ' '))
    }
}

# ---------------------------------------------------------------- device gate

$previous = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $devices = (& $adb devices 2>&1 | Out-String)
}
finally {
    $ErrorActionPreference = $previous
}$serialSeen = '(?m)^' + [regex]::Escape($Serial) + '\s+(device|unauthorized|offline)\s*$'
if ($devices -notmatch $serialSeen) {
    throw "adb cannot see serial '$Serial'. Attach the device, enable USB debugging and authorize this host. adb devices said:`n$devices"
}
if ($devices -match ('(?m)^' + [regex]::Escape($Serial) + '\s+(unauthorized|offline)\s*$')) {
    throw "adb device '$Serial' is unauthorized or offline. Unlock the phone and accept the USB-debugging prompt."
}

$apiRaw = (Invoke-Adb -AdbArgs @('shell', 'getprop', 'ro.build.version.sdk')).Text.Trim()
if ($apiRaw -notmatch '^\d+$') {
    throw "Could not read ro.build.version.sdk from '$Serial': $apiRaw"
}
$apiLevel = [int]$apiRaw
if ($apiLevel -lt 29) {
    throw "R17 needs at least API 29. This device reports API $apiLevel."
}
if ($apiLevel -ne 29 -and -not $AllowApi30Plus) {
    throw "R17's verdicts are defined on the API 29 baseline. This device reports API $apiLevel. Re-run with -AllowApi30Plus for a deliberate API 30+ run; the summary records the actual API and no API 34/35-only claim is made."
}
$scopeLabel = if ($apiLevel -eq 29) { 'API 29 baseline' } else { "API $apiLevel (deliberate API 30+ run)" }

if (-not (Test-Path -LiteralPath $OutDir)) {
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
}
$OutDirFull = (Resolve-Path -LiteralPath $OutDir).Path

$stayOnOriginal = ''
$stayOnChanged = $false
if (-not $DryRun) {
    # A stay-on-while-plugged-in setting woke the device mid-window in the
    # 2026-11-26 baseline (B1 caveat). Record it and clear it for this run, then
    # restore it after the cases.
    $stayOnOriginal = (Invoke-Adb -AdbArgs @('shell', 'settings', 'get', 'global', 'stay_on_while_plugged_in')).Text.Trim()
    if ($stayOnOriginal -match '^\d+$' -and [int]$stayOnOriginal -ne 0) {
        $null = Invoke-Adb -AdbArgs @('shell', 'svc', 'power', 'stayon', 'false')
        $stayOnChanged = $true
    }
}

# ---------------------------------------------------------------- capture

function Get-Pids {
    param([string]$Name)
    # Android's pidof matches the 15-character comm, so the 16-character
    # package name can never match there. Try it first, then fall back to
    # ps -A and accept either the full name or its 15-character truncation.
    $r = Invoke-Adb -AdbArgs @('shell', 'pidof', $Name)
    $t = $r.Text.Trim()
    if ($t) {
        $direct = @($t -split '\s+' | Where-Object { $_ -match '^\d+$' })
        if ($direct.Count -gt 0) { return $direct }
    }
    $ps = Invoke-Adb -AdbArgs @('shell', 'ps', '-A')
    $short = $Name.Substring(0, [Math]::Min(15, $Name.Length))
    $found = New-Object System.Collections.ArrayList
    foreach ($line in ($ps.Text -split "`r?`n")) {
        $m = [regex]::Match($line, '^\S+\s+(\d+)\s+\d+\s+.*?\s(\S+)\s*$')
        if (-not $m.Success) { continue }
        $proc = $m.Groups[2].Value
        if ($proc -eq $Name -or $proc -eq $short) {
            [void]$found.Add($m.Groups[1].Value)
        }
    }
    return @($found | Select-Object -Unique)
}

function Get-FgsState {
    param([string]$Text)
    $present = $Text -match [regex]::Escape($SERVICE)
    $foreground = $false
    if ($present) {
        $blocks = New-Object System.Collections.ArrayList
        $current = $null
        foreach ($line in ($Text -split "`r?`n")) {
            if ($line -match 'ServiceRecord\s*\{') {
                if ($null -ne $current) { [void]$blocks.Add(($current -join "`n")) }
                $current = @($line)
            }
            elseif ($null -ne $current) {
                $current += $line
            }
        }
        if ($null -ne $current) { [void]$blocks.Add(($current -join "`n")) }
        foreach ($block in $blocks) {
            if ($block -match [regex]::Escape($SERVICE) -and $block -match 'isForeground\s*=\s*true') {
                $foreground = $true
            }
        }
        if (-not $foreground) {
            $loose = [regex]::Escape($SERVICE) + '[\s\S]{0,6000}?isForeground\s*=\s*true|isForeground\s*=\s*true[\s\S]{0,6000}?' + [regex]::Escape($SERVICE)
            if ($Text -match $loose) { $foreground = $true }
        }
    }
    return [pscustomobject]@{ Present = [bool]$present; IsForeground = [bool]$foreground }
}

function Get-NotificationState {
    $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'notification', '--noredact')
    if ($r.Text -match 'Unknown option|usage: dumpsys notification|Invalid argument') {
        $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'notification')
    }
    $lines = @($r.Text -split "`r?`n" | Where-Object { $_ -match [regex]::Escape($PKG) })
    $idSeen = @($lines | Where-Object { $_ -match ('\b' + $NOTIF_ID + '\b') }).Count -gt 0
    $channelSeen = @($lines | Where-Object { $_ -match [regex]::Escape($CHANNEL) }).Count -gt 0
    # PRESENT must mean A LIVE NOTIFICATION, not "some line mentions the app".
    # 2026-12-08, API 33 measured: with POST_NOTIFICATIONS denied, dumpsys still
    # prints `AppSettings: com.crush.mobile` and a `stop :` line, and the old
    # `Present = lines.Count -gt 0` reported a notification that did not exist.
    # A real one always appears as a NotificationRecord carrying the id.
    $recordSeen = @($lines | Where-Object { $_ -match 'NotificationRecord' }).Count -gt 0
    return [pscustomobject]@{
        Present    = [bool]($recordSeen -or $idSeen -or $channelSeen)
        LineCount  = $lines.Count
        Text       = ($lines -join "`n")
        HasId      = [bool]$idSeen
        HasChannel = [bool]$channelSeen
        HasRecord  = [bool]$recordSeen
        Code       = $r.Code
    }
}

function Get-PowerState {
    $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'power')
    $wakeLines = @($r.Text -split "`r?`n" | Where-Object { $_ -match 'crush' })
    $lines = @($r.Text -split "`r?`n" | Where-Object { $_ -match 'crush|mWakefulness|mScreenOn|Wake Locks' })
    $wakefulness = ''
    if ($r.Text -match 'mWakefulness=(\w+)') { $wakefulness = $Matches[1] }
    $screenOn = ''
    if ($r.Text -match 'mScreenOn=(true|false)') { $screenOn = $Matches[1] }
    return [pscustomobject]@{
        Text        = ($lines -join "`n")
        WakeText    = ($wakeLines -join "`n")
        WakePresent = ($wakeLines.Count -gt 0)
        WakeTagSeen = ($r.Text -match [regex]::Escape($WAKE_TAG))
        Wakefulness = $wakefulness
        ScreenOn    = $screenOn
        Code        = $r.Code
    }
}

function Get-IdleState {
    $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'deviceidle')
    $state = 'unknown'
    if ($r.Text -match 'mState=(\w+)') { $state = $Matches[1] }
    return [pscustomobject]@{ Text = $r.Text; State = $state; Code = $r.Code }
}

function Get-ResumedState {
    $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'activity', 'activities')
    # FOCUS SOURCE (2026-12-08, API 33 measured): `dumpsys window windows` does
    # NOT carry mCurrentFocus on Android 13 - only the full `dumpsys window`
    # does. API 29 carries it in both. Try the full dump first, then fall back
    # to the per-window dump for builds where only that one has it.
    $w = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'window')
    if (-not ($w.Text -match 'mCurrentFocus=')) {
        $w = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'window', 'windows')
    }
    $lines = @($r.Text -split "`r?`n" | Where-Object { $_ -match 'ResumedActivity|mFocusedActivity|topResumedActivity' })
    $focusLines = @($w.Text -split "`r?`n" | Where-Object { $_ -match 'mCurrentFocus|mFocusedApp' })
    # RESUMED SYNTAX (2026-12-08, API 33 measured): Android 13 prints
    # `topResumedActivity=ActivityRecord{...}` with an EQUALS sign, while
    # Android 10 prints `mResumedActivity: ActivityRecord{...}` with a colon.
    # The old colon-only pattern matched NOTHING on API 33, so appResumed was
    # always false and every case was recorded NOT-PERFORMED while the app was
    # plainly in the foreground. Accept both separators and the bare
    # `ResumedActivity:` spelling some OEMs emit.
    $appResumed = ($r.Text -match '(mResumedActivity|ResumedActivity|topResumedActivity)\s*[:=][^\n]*com\.crush\.mobile')
    $focusSeen = ($w.Text -match 'mCurrentFocus=')
    $appFocused = ($w.Text -match 'mCurrentFocus=Window\{[^}\r\n]*com\.crush\.mobile')
    $appForeground = if ($focusSeen) { ($appResumed -and $appFocused) } else { $appResumed }
    return [pscustomobject]@{
        Text          = ($lines -join "`n")
        FocusText     = ($focusLines -join "`n")
        AppResumed    = [bool]$appResumed
        AppFocused    = [bool]$appFocused
        AppForeground = [bool]$appForeground
        Code          = $r.Code
    }
}

function Read-OomAdj {
    param([string]$TargetPid)
    # NOTE: the parameter cannot be named $Pid: PowerShell's automatic $PID is
    # read-only and case-insensitive.
    $r = Invoke-Adb -AdbArgs @('shell', 'cat', "/proc/$TargetPid/oom_score_adj")
    $v = $r.Text.Trim()
    if ($r.Code -eq 0 -and $v -match '^-?\d+$') { return $v }
    # adb shell (uid 2000) cannot read another app's /proc entry on API 29.
    # run-as executes as the app UID, which owns both the app and its child.
    $r2 = Invoke-Adb -AdbArgs @('shell', 'run-as', $PKG, 'cat', "/proc/$TargetPid/oom_score_adj")
    $v2 = $r2.Text.Trim()
    if ($r2.Code -eq 0 -and $v2 -match '^-?\d+$') { return $v2 }
    return 'unreadable'
}

function Get-OomText {
    param([string[]]$AppPids, [string[]]$EnginePids)
    $rows = New-Object System.Collections.ArrayList
    foreach ($p in @($AppPids)) {
        [void]$rows.Add("app $p = $(Read-OomAdj $p)")
    }
    foreach ($p in @($EnginePids)) {
        [void]$rows.Add("engine $p = $(Read-OomAdj $p)")
    }
    if ($rows.Count -eq 0) { [void]$rows.Add('no app or engine pid') }
    return ($rows -join "`n")
}

function Get-LogcatText {
    $r = Invoke-Adb -AdbArgs @('logcat', '-d', '-v', 'time')
    $lines = @($r.Text -split "`r?`n" | Where-Object {
        $_ -match 'Killing .*com\.crush\.mobile|GarbageClean|OneKeyClean|FATAL|ForegroundService'
    })
    return [pscustomobject]@{ Text = ($lines -join "`n"); Count = $lines.Count; Code = $r.Code }
}

function Get-AppLog {
    $r = Invoke-Adb -AdbArgs @('shell', 'run-as', $PKG, 'cat', 'files/app.log')
    $ok = ($r.Code -eq 0) -and ($r.Text -notmatch '^run-as:') -and ($r.Text.Trim().Length -gt 0)
    $lines = @($r.Text -split "`r?`n")
    if ($lines.Count -gt 80) {
        $tail = $lines[($lines.Count - 80)..($lines.Count - 1)] -join "`n"
    }
    else {
        $tail = $lines -join "`n"
    }
    if (-not $ok) {
        $first = @($lines | Where-Object { $_ -match '.' } | Select-Object -First 1)
        $tail = 'app.log unavailable: ' + ($first -join ' ')
    }
    return [pscustomobject]@{ Text = $tail; Ok = [bool]$ok; Code = $r.Code }
}

function Save-Screenshot {
    param([string]$CaseDir, [string]$Prefix)
    $remote = "/data/local/tmp/r17-$Prefix.png"
    $local = Join-Path $CaseDir "$Prefix.png"
    $null = Invoke-Adb -AdbArgs @('shell', 'screencap', '-p', $remote)
    $pull = Invoke-Adb -AdbArgs @('pull', $remote, $local)
    $null = Invoke-Adb -AdbArgs @('shell', 'rm', '-f', $remote)
    return [pscustomobject]@{ Path = $local; Ok = (Test-Path -LiteralPath $local); PullCode = $pull.Code }
}

function Get-Snapshot {
    param(
        [string]$CaseName,
        [string]$Label,
        [datetime]$CaseStart,
        [string]$CaseDir
    )
    $captured = Get-Date
    $elapsed = [int]($captured - $CaseStart).TotalSeconds

    $appPids = @(Get-Pids $PKG)
    $enginePids = @(Get-Pids 'libcrush.so')

    $psResult = Invoke-Adb -AdbArgs @('shell', 'ps', '-A')
    $psLines = @($psResult.Text -split "`r?`n" | Where-Object { $_ -match 'com\.crush\.mobile|libcrush\.so' })

    $svcResult = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'activity', 'services', $PKG)
    $fgs = Get-FgsState $svcResult.Text

    $notif = Get-NotificationState
    $power = Get-PowerState
    $oom = Get-OomText -AppPids $appPids -EnginePids $enginePids
    $idle = Get-IdleState
    $resumed = Get-ResumedState
    $logcat = Get-LogcatText
    $appLog = Get-AppLog
    $shot = Save-Screenshot -CaseDir $CaseDir -Prefix "$CaseName-$Label"

    $snap = [pscustomobject]@{
        Label           = $Label
        CapturedAt      = $captured
        Elapsed         = $elapsed
        AppPids         = $appPids
        EnginePids      = $enginePids
        PsText          = ($psLines -join "`n")
        ServicesText    = $svcResult.Text
        FgsPresent      = [bool]$fgs.Present
        FgsForeground   = [bool]$fgs.IsForeground
        NotifPresent    = [bool]$notif.Present
        NotifLineCount  = $notif.LineCount
        NotifHasId      = [bool]$notif.HasId
        NotifHasChannel = [bool]$notif.HasChannel
        NotifText       = $notif.Text
        PowerText       = $power.Text
        WakeText        = $power.WakeText
        WakePresent     = [bool]$power.WakePresent
        WakeTagSeen     = [bool]$power.WakeTagSeen
        Wakefulness     = $power.Wakefulness
        ScreenOn        = $power.ScreenOn
        OomText         = $oom
        IdleText        = $idle.Text
        IdleState       = $idle.State
        ResumedText     = $resumed.Text
        FocusText       = $resumed.FocusText
        AppResumed      = [bool]$resumed.AppResumed
        AppFocused      = [bool]$resumed.AppFocused
        AppForeground   = [bool]$resumed.AppForeground
        LogcatText      = $logcat.Text
        LogcatCount     = $logcat.Count
        AppLogText      = $appLog.Text
        AppLogOk        = [bool]$appLog.Ok
        Screenshot      = $shot.Path
        ScreenshotOk    = [bool]$shot.Ok
    }

    $shotName = if ($snap.ScreenshotOk) { Split-Path -Leaf $snap.Screenshot } else { 'NOT CAPTURED' }
    $body = @"
# R17 snapshot - $CaseName / $Label

- captured: $($snap.CapturedAt.ToString('o'))
- elapsed_s: $elapsed (T0: since case start; later: since action completion)
- screenshot: $shotName

## ps -A (app and libcrush.so)
$($snap.PsText)

## dumpsys activity services $PKG
$($snap.ServicesText)

## dumpsys notification --noredact (lines mentioning $PKG)
$($snap.NotifText)

## dumpsys power (wake-lock/screen lines)
$($snap.PowerText)

## /proc/<pid>/oom_score_adj
$($snap.OomText)

## dumpsys deviceidle
$($snap.IdleText)

## dumpsys activity activities (resumed/focus lines)
$($snap.ResumedText)

## dumpsys window windows (focus lines)
$($snap.FocusText)

## logcat -d (filtered)
$($snap.LogcatText)

## files/app.log (last 80 lines)
$($snap.AppLogText)
"@
    Write-TextFile -Path (Join-Path $CaseDir "snapshot-$Label.txt") -Text $body
    return $snap
}

# ---------------------------------------------------------------- timing

function Wait-UntilSecond {
    param([datetime]$Start, [int]$Seconds)
    $remaining = ($Start.AddSeconds($Seconds) - (Get-Date)).TotalSeconds
    if ($remaining -gt 0) {
        Start-Sleep -Milliseconds ([int]([Math]::Ceiling($remaining) * 1000))
    }
}

function Wait-AppResumed {
    param([int]$TimeoutSec = 60)
    $start = Get-Date
    $lastNotice = -100
    while ($true) {
        $resumed = Get-ResumedState
        if ($resumed.AppForeground) { return $true }
        $elapsed = [int]((Get-Date) - $start).TotalSeconds
        if ($elapsed -ge $TimeoutSec) { return $false }
        if (($elapsed - $lastNotice) -ge 10) {
            Write-Host ("[{0,3}s] UNLOCK AND BRING THE APP TO THE FOREGROUND (waiting for the app to be foreground)" -f $elapsed) -ForegroundColor Yellow
            $lastNotice = $elapsed
        }
        Start-Sleep -Seconds 5
    }
}

function Wait-ForegroundService {
    param([int]$TimeoutSec = 180)
    $start = Get-Date
    $lastNotice = -100
    while ($true) {
        $elapsed = [int]((Get-Date) - $start).TotalSeconds
        if ($elapsed -ge $TimeoutSec) { break }
        $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'activity', 'services', $PKG)
        $fgs = Get-FgsState $r.Text
        if ($fgs.Present -and $fgs.IsForeground) { return $fgs }
        if (($elapsed - $lastNotice) -ge 10) {
            $appAlive = @(Get-Pids $PKG).Count -gt 0
            $hint = if ($appAlive) { 'app process is running' } else { 'app process is NOT running - launch and unlock it first' }
            Write-Host ("[{0,3}s] START A RUN IN THE APP NOW  ({1}; waiting for {2}.isForeground=true, timeout {3}s)" -f $elapsed, $hint, $SERVICE, $TimeoutSec) -ForegroundColor Yellow
            $lastNotice = $elapsed
        }
        Start-Sleep -Seconds 5
    }
    return $null
}

function Fail-Precondition {
    param([string]$CaseName)
    $snapshot = (Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'activity', 'services', $PKG)).Text
    $body = @"
# R17 precondition failed - $CaseName

- at: $((Get-Date).ToString('o'))
- device: $Serial (API $apiLevel)
- expected: the foreground service with isForeground=true
- result: not observed within 180 s

No case was measured. This is an explicit failure, not a pass.

## Last dumpsys activity services $PKG
$snapshot
"@
    Write-TextFile -Path (Join-Path $OutDirFull 'PRECONDITION-FAILED.md') -Text $body
    throw "Precondition failed: $SERVICE never reported isForeground=true within 180 s. Start a chat/code run in the app and retry. No R17 pass was recorded."
}

# ---------------------------------------------------------------- verdict

function Format-Pids {
    param($Pids)
    $a = @($Pids)
    if ($a.Count -eq 0) { return 'none' }
    return ($a -join ', ')
}

function Test-PidIntersects {
    param([string[]]$A, [string[]]$B)
    foreach ($x in @($A)) {
        if (@($B) -contains $x) { return $true }
    }
    return $false
}

function New-Verdict {
    param([string]$Verdict, [string]$Reason)
    return [pscustomobject]@{ Verdict = $Verdict; Reason = $Reason }
}

function Get-CaseVerdict {
    param(
        [string]$CaseName,
        $T0,
        $End,
        [bool]$ActionOk,
        [bool]$DozeEngaged,
        [bool]$AppLogOk,
        [bool]$KillBackgrounded = $true
    )
    if (-not $ActionOk) {
        return New-Verdict 'NOT-PERFORMED' 'the case action did not complete (non-zero exit)'
    }
    if (-not $T0.FgsForeground) {
        return New-Verdict 'NOT-PERFORMED' 'the foreground service was not foreground at T0'
    }
    if ($T0.AppPids.Count -eq 0) {
        return New-Verdict 'NOT-PERFORMED' 'app process was absent at T0'
    }
    if ($T0.EnginePids.Count -eq 0) {
        return New-Verdict 'NOT-PERFORMED' 'no libcrush.so engine child was present at T0; no run was in flight'
    }
    if (($CaseName -eq 'screen-off' -or $CaseName -eq 'home') -and -not $T0.AppForeground) {
        return New-Verdict 'NOT-PERFORMED' 'the app was not the resumed and focused activity at T0; unlock it and bring it to the foreground before this case'
    }
    if ($CaseName -eq 'screen-off' -and $T0.Wakefulness -and $T0.Wakefulness -ne 'Awake') {
        return New-Verdict 'NOT-PERFORMED' "screen was not awake at T0 (mWakefulness=$($T0.Wakefulness)); KEYCODE_POWER would have woken it instead of sleeping it"
    }

    $sameApp = Test-PidIntersects $T0.AppPids $End.AppPids
    $sameEngine = Test-PidIntersects $T0.EnginePids $End.EnginePids

    if ($CaseName -eq 'screen-off') {
        $screenOff = ($End.ScreenOn -eq 'false') -or
            ($End.Wakefulness -and $End.Wakefulness -ne 'Awake')
        if (-not $screenOff) {
            return New-Verdict 'NOT-PERFORMED' "the screen was not off at the final snapshot (mScreenOn=$($End.ScreenOn), mWakefulness=$($End.Wakefulness)); the device woke during the case, so this window did not test screen-off"
        }
    }

    switch ($CaseName) {
        'force-stop' {
            if ($End.AppPids.Count -eq 0) {
                $stale = if ($End.FgsPresent) { '; a stale service record remained without a process' } else { '' }
                return New-Verdict 'CONTROL-DIED-AS-EXPECTED' "force-stop removed the app process; control only, not a survival pass$stale"
            }
            return New-Verdict 'FAIL' "force-stop did not remove the app process (app pids: $(Format-Pids $End.AppPids)); the control is invalid"
        }
        'kill' {
            if (-not $KillBackgrounded) {
                return New-Verdict 'NOT-PERFORMED' 'the app was still in the foreground immediately before am kill; am kill only targets background processes, so this case did not exercise FGS protection'
            }
            if ($End.AppForeground) {
                return New-Verdict 'NOT-PERFORMED' 'the app was still focused in the foreground after HOME; am kill only targets background processes, so this case did not exercise FGS protection'
            }
            if ($sameApp -and $End.FgsForeground) {
                if (-not $AppLogOk) {
                    return New-Verdict 'NOT-PERFORMED' 'app and FGS survived am kill but the required app.log capture failed; evidence is incomplete'
                }
                $engineNote = if ($sameEngine) { 'engine child also survived' } else { 'engine child did NOT survive; this verdict covers FGS protection of the app process only' }
                return New-Verdict 'PASS' "the same app pid and the foreground service survived am kill ($engineNote); this is FGS protection, not process-death recovery"
            }
            return New-Verdict 'FAIL' "am kill removed the app process or the foreground service (app_alive=$($End.AppPids.Count -gt 0), fgs_foreground=$($End.FgsForeground))"
        }
        'doze' {
            if (-not $DozeEngaged) {
                return New-Verdict 'NOT-PERFORMED' 'deviceidle never reported mState=IDLE; Doze was not exercised'
            }
            if ($End.IdleState -ne 'IDLE') {
                return New-Verdict 'NOT-PERFORMED' "Doze left IDLE before the final snapshot (mState=$($End.IdleState)); the final observation was not inside Doze"
            }
        }
    }

    if ($CaseName -eq 'home' -and $End.AppForeground) {
        return New-Verdict 'NOT-PERFORMED' 'the app was still focused in the foreground at the final snapshot; HOME did not background it, so survival would not test backgrounding'
    }

    $survived = $sameApp -and $End.FgsForeground -and $sameEngine
    $detail = "app_same_pid=$sameApp fgs_foreground=$($End.FgsForeground) engine_same_pid=$sameEngine app_pids=$(Format-Pids $End.AppPids) engine_pids=$(Format-Pids $End.EnginePids)"
    if ($survived) {
        if (-not $AppLogOk) {
            return New-Verdict 'NOT-PERFORMED' "survival was observed but the required app.log capture failed; evidence is incomplete ($detail)"
        }
        return New-Verdict 'PASS' $detail
    }
    return New-Verdict 'FAIL' $detail
}

function Get-ActionLabel {
    param([string]$CaseName)
    switch ($CaseName) {
        'screen-off' { return 'input keyevent KEYCODE_POWER' }
        'home'       { return 'input keyevent KEYCODE_HOME' }
        'doze'       { return 'dumpsys deviceidle force-idle' }
        'kill'       { return 'input keyevent KEYCODE_HOME; am kill com.crush.mobile' }
        'force-stop' { return 'am force-stop com.crush.mobile' }
    }
}

function Write-CaseManifest {
    param(
        [string]$CaseName,
        [string]$CaseDir,
        [datetime]$CaseStart,
        [datetime]$ActionAt,
        [int]$ActionCode,
        [string]$ActionText,
        [bool]$DozeEngaged,
        [string]$DozeRelease,
        [string]$ScreenRestore,
        $T0,
        $Mid,
        $End,
        $Verdict
    )

    $rows = New-Object System.Collections.ArrayList
    foreach ($s in @($T0, $Mid, $End)) {
        if ($null -eq $s) { continue }
        $idFlag = if ($s.NotifHasId) { 'yes' } else { 'no' }
        $channelFlag = if ($s.NotifHasChannel) { 'yes' } else { 'no' }
        $tagFlag = if ($s.WakeTagSeen) { 'yes' } else { 'no' }
        $notif = if ($s.NotifPresent) {
            "present (lines=$($s.NotifLineCount), id4127=$idFlag, channel=$channelFlag)"
        }
        else { 'none observed' }
        $fgs = if ($s.FgsForeground) { 'isForeground=true' }
               elseif ($s.FgsPresent) { 'present, not foreground' }
               else { 'absent' }
        $wake = if ($s.WakePresent) { 'present' } else { 'none observed' }
        $foregroundFlag = if ($s.AppForeground) { 'yes' } else { 'no' }
        [void]$rows.Add("| $($s.Label) | $($s.CapturedAt.ToString('HH:mm:ss')) | $($s.Elapsed) | $(Format-Pids $s.AppPids) | $(Format-Pids $s.EnginePids) | $fgs | $foregroundFlag | $notif | $wake | $tagFlag | $($s.Wakefulness) | $($s.IdleState) |")
    }

    $oomSections = New-Object System.Collections.ArrayList
    $fence = '```'
    foreach ($s in @($T0, $Mid, $End)) {
        if ($null -eq $s) { continue }
        [void]$oomSections.Add("### $($s.Label)`n`n$fence`n$($s.OomText)`n$fence")
    }

    $semantics = switch ($CaseName) {
        'screen-off' {
            'The screen was put to sleep with KEYCODE_POWER. PASS requires the app to be the resumed and focused activity at T0, the same app pid, the FGS foreground and the same engine pid at the final snapshot. The harness sends KEYCODE_WAKEUP after the final snapshot so the operator can continue; that does not unlock the device.'
        }
        'home' {
            'HOME backgrounding. PASS requires the app to be the resumed and focused activity at T0, then the same app pid, the FGS foreground and the same engine pid, with the app no longer in the foreground at the final snapshot.'
        }
        'doze' {
            'Forced Doze. PASS requires Doze to have engaged (mState=IDLE), the same app pid, the FGS foreground and the same engine pid. Doze suspends network; this case does not assert that a provider call completed while idle. The harness always runs dumpsys deviceidle unforce after the final snapshot.'
        }
        'kill' {
            'HOME is sent first, then am kill. am kill only targets background processes: a visible app would survive regardless of the FGS, so the app must not be resumed for the test to mean anything. PASS means the same app pid and the FGS survived while backgrounded. That is FGS protection, not process-death recovery. Engine survival is reported separately: a dead engine with a live app is not a PASS for the execution, only for FGS protection.'
        }
        'force-stop' {
            'force-stop is the control. The expected outcome is death of the package and its service; CONTROL-DIED-AS-EXPECTED is not a survival pass. A surviving package makes the control invalid (FAIL).'
        }
    }

    $manifest = @"
# R17 background case - $CaseName

- Device: $Serial (API $apiLevel)
- Case: $CaseName
- Action: $(Get-ActionLabel $CaseName)
- Case start: $($CaseStart.ToString('o'))
- Action issued: $($ActionAt.ToString('o'))
- Action exit code: $ActionCode
- Wait target: T+30 s and T+$([Math]::Min($WaitSeconds, $FINAL_CAP)) s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
$($rows -join "`n")

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

$($oomSections -join "`n`n")

## Action output

``````
$ActionText
``````

## Restoration after the final snapshot

- Doze engaged (doze case only): $(if ($DozeEngaged) { 'yes' } else { 'no' })
- Doze release: $(if ($DozeRelease) { $DozeRelease.Trim() } else { 'n/a' })
- Screen restore: $(if ($ScreenRestore) { $ScreenRestore.Trim() } else { 'n/a' })

## Verdict

**$($Verdict.Verdict)**

Reason: $($Verdict.Reason)

## Case semantics

$semantics

## Limits (applies to this case)

- Scope: $scopeLabel. API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching ``$MASK_PATTERN`` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
"@
    Write-TextFile -Path (Join-Path $CaseDir 'MANIFEST.md') -Text $manifest
}

# ---------------------------------------------------------------- case runner

function Invoke-Case {
    param([string]$CaseName)

    Write-Host ""
    Write-Host "=== R17 case: $CaseName ===" -ForegroundColor Cyan

    $pre = Wait-ForegroundService -TimeoutSec 180
    if ($null -eq $pre) { Fail-Precondition -CaseName $CaseName }

    $caseDir = Join-Path $OutDirFull $CaseName
    if (-not (Test-Path -LiteralPath $caseDir)) {
        New-Item -ItemType Directory -Force -Path $caseDir | Out-Null
    }

    if ($CaseName -eq 'screen-off' -or $CaseName -eq 'home') {
        $resumedOk = Wait-AppResumed -TimeoutSec 60
        if (-not $resumedOk) {
            Write-Host "The app is still not the resumed activity; this case will be recorded NOT-PERFORMED." -ForegroundColor Yellow
        }
    }

    $caseStart = Get-Date
    $t0 = Get-Snapshot -CaseName $CaseName -Label 'T0' -CaseStart $caseStart -CaseDir $caseDir

    $actionAt = Get-Date
    $actionText = ''
    $actionCode = 0
    $dozeIssued = $false
    $dozeEngaged = $false
    $dozeRelease = ''
    $screenRestore = ''
    $killBackgrounded = $true
    $mid = $null
    $end = $null

    try {
        switch ($CaseName) {
            'screen-off' {
                $r = Invoke-Adb -AdbArgs @('shell', 'input', 'keyevent', 'KEYCODE_POWER')
                $actionText = $r.Text
                $actionCode = $r.Code
            }
            'home' {
                $r = Invoke-Adb -AdbArgs @('shell', 'input', 'keyevent', 'KEYCODE_HOME')
                $actionText = $r.Text
                $actionCode = $r.Code
            }
            'doze' {
                $r = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'deviceidle', 'force-idle')
                $actionText = $r.Text
                $actionCode = $r.Code
                $dozeIssued = $true
                if ($r.Code -eq 0) {
                    $deadline = (Get-Date).AddSeconds(20)
                    do {
                        Start-Sleep -Seconds 2
                        $idle = Get-IdleState
                        if ($idle.State -eq 'IDLE') { $dozeEngaged = $true; break }
                    } while ((Get-Date) -lt $deadline)
                }
            }
            'kill' {
                # NOT $home: PowerShell's automatic $HOME is read-only.
                $homeKey = Invoke-Adb -AdbArgs @('shell', 'input', 'keyevent', 'KEYCODE_HOME')
                $killBackgrounded = $false
                $deadline = (Get-Date).AddSeconds(10)
                do {
                    Start-Sleep -Seconds 2
                    $preKill = Get-ResumedState
                    $killBackgrounded = -not $preKill.AppForeground
                } while (-not $killBackgrounded -and (Get-Date) -lt $deadline)
                if (-not $killBackgrounded) {
                    Write-Host "WARNING: the app is still in the foreground after HOME; am kill will not test background protection." -ForegroundColor Yellow
                }
                $r = Invoke-Adb -AdbArgs @('shell', 'am', 'kill', $PKG)
                $actionText = "HOME first: $($homeKey.Text)`nkill: $($r.Text)"
                $actionCode = if ($homeKey.Code -ne 0) { $homeKey.Code } else { $r.Code }
            }
            'force-stop' {
                $r = Invoke-Adb -AdbArgs @('shell', 'am', 'force-stop', $PKG)
                $actionText = $r.Text
                $actionCode = $r.Code
            }
        }

        $waitStart = Get-Date
        $finalSec = [Math]::Min($WaitSeconds, $FINAL_CAP)
        $midSec = 30

        if ($finalSec -gt ($midSec + 5)) {
            Wait-UntilSecond -Start $waitStart -Seconds $midSec
            $mid = Get-Snapshot -CaseName $CaseName -Label 'T30' -CaseStart $waitStart -CaseDir $caseDir
            Wait-UntilSecond -Start $waitStart -Seconds $finalSec
        }
        else {
            Write-Host "WaitSeconds=$WaitSeconds is <= 30 s; the T+30 snapshot is skipped and only T+$finalSec is captured." -ForegroundColor DarkYellow
            Wait-UntilSecond -Start $waitStart -Seconds $finalSec
        }

        $end = Get-Snapshot -CaseName $CaseName -Label ('T' + $finalSec) -CaseStart $waitStart -CaseDir $caseDir
    }
    finally {
        if ($dozeIssued) {
            $release = Invoke-Adb -AdbArgs @('shell', 'dumpsys', 'deviceidle', 'unforce')
            $dozeRelease = $release.Text
            if ($release.Code -ne 0) {
                $dozeRelease = "unforce failed (exit $($release.Code)): $dozeRelease"
            }
        }
        if ($CaseName -eq 'screen-off') {
            $wake = Invoke-Adb -AdbArgs @('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
            $screenRestore = $wake.Text
        }
    }

    if ($null -eq $end) {
        throw "Case '$CaseName' produced no final snapshot. No verdict was recorded."
    }

    $actionOk = ($actionCode -eq 0)
    $appLogOk = ($t0.AppLogOk -and $end.AppLogOk)
    $verdict = Get-CaseVerdict -CaseName $CaseName -T0 $t0 -End $end -ActionOk $actionOk -DozeEngaged $dozeEngaged -AppLogOk $appLogOk -KillBackgrounded $killBackgrounded

    Write-CaseManifest -CaseName $CaseName -CaseDir $caseDir -CaseStart $caseStart -ActionAt $actionAt `
        -ActionCode $actionCode -ActionText $actionText -DozeEngaged $dozeEngaged `
        -DozeRelease $dozeRelease -ScreenRestore $screenRestore -T0 $t0 -Mid $mid -End $end -Verdict $verdict

    Write-Host ("Verdict: {0}  ({1})" -f $verdict.Verdict, $verdict.Reason) -ForegroundColor $(if ($verdict.Verdict -eq 'PASS') { 'Green' } elseif ($verdict.Verdict -eq 'FAIL') { 'Red' } else { 'Yellow' })

    return [pscustomobject]@{
        Case       = $CaseName
        Action     = Get-ActionLabel $CaseName
        AppT0      = ($t0.AppPids.Count -gt 0)
        AppEnd     = ($end.AppPids.Count -gt 0)
        EngineEnd  = ($end.EnginePids.Count -gt 0)
        FgsEnd     = [bool]$end.FgsForeground
        NotifEnd   = [bool]$end.NotifPresent
        Verdict    = $verdict.Verdict
        Reason     = $verdict.Reason
    }
}

# ---------------------------------------------------------------- main

if ($DryRun) {
    $dryDir = Join-Path $OutDirFull 'dry-run'
    New-Item -ItemType Directory -Force -Path $dryDir | Out-Null
    Write-Host "Dry run: capturing one snapshot with no action..."
    $snap = Get-Snapshot -CaseName 'dry-run' -Label 'T0' -CaseStart (Get-Date) -CaseDir $dryDir
    Write-Host ("Dry run captured: app=$(Format-Pids $snap.AppPids) engine=$(Format-Pids $snap.EnginePids) " +
        "fgs_foreground=$($snap.FgsForeground) notif_present=$($snap.NotifPresent) " +
        "screen_on=$($snap.ScreenOn) app_log_ok=$($snap.AppLogOk)")
    Write-Host "oom: $($snap.OomText -replace "`n", '; ')"
    exit 0
}

$cases = if ($Case -eq 'all') {
    @('screen-off', 'home', 'doze', 'kill', 'force-stop')
}
else {
    @($Case)
}

$startedAt = Get-Date
Write-Host "R17 background-survival harness" -ForegroundColor Cyan
Write-Host "device: $Serial ($scopeLabel)  wait: $WaitSeconds s (final snapshot capped at $FINAL_CAP s)"
Write-Host "evidence: $OutDirFull"
Write-Host "The service must be started by a real run. This harness does not start runs or the app."

$results = New-Object System.Collections.ArrayList
foreach ($c in $cases) {
    $r = Invoke-Case -CaseName $c
    [void]$results.Add($r)
    if ($c -eq 'screen-off') {
        Write-Host "Before the next case: unlock the device and bring the app to the foreground. The home case requires the app to be resumed at T0." -ForegroundColor Yellow
    }
    if ($c -eq 'kill' -and -not $r.AppEnd) {
        Write-Host "The app died in the kill case. Relaunch it, unlock it, and start a new run before the next case." -ForegroundColor Yellow
    }
}

$finishedAt = Get-Date
if ($stayOnChanged) {
    # Restore the user's setting: this harness may change it only for the
    # screen-off window, never permanently.
    $null = Invoke-Adb -AdbArgs @('shell', 'settings', 'put', 'global', 'stay_on_while_plugged_in', $stayOnOriginal)
}
$bool = { param([bool]$v) if ($v) { 'yes' } else { 'no' } }

$summary = New-Object System.Collections.ArrayList
[void]$summary.Add('# R17 background-survival run')
[void]$summary.Add('')
[void]$summary.Add("- device: $Serial ($scopeLabel)")
[void]$summary.Add("- started: $($startedAt.ToString('o'))")
[void]$summary.Add("- finished: $($finishedAt.ToString('o'))")
[void]$summary.Add("- wait target: T+30 s and T+$([Math]::Min($WaitSeconds, $FINAL_CAP)) s")
[void]$summary.Add("- stay_on_while_plugged_in: original=$stayOnOriginal changed=$(& $bool $stayOnChanged)")
[void]$summary.Add('- scope: ' + $scopeLabel + '; LMK is NOT-PERFORMED')
if ($apiLevel -eq 29) {
    [void]$summary.Add('- API 30+ not performed on this run')
} else {
    [void]$summary.Add("- device API $apiLevel; API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level")
}
[void]$summary.Add('')
[void]$summary.Add('| case | action | app T0 | app end | engine end | FGS end | notification end | verdict | reason |')
[void]$summary.Add('|---|---|---|---|---|---|---|---|---|')
foreach ($r in $results) {
    [void]$summary.Add("| $($r.Case) | $($r.Action) | $(& $bool $r.AppT0) | $(& $bool $r.AppEnd) | $(& $bool $r.EngineEnd) | $(& $bool $r.FgsEnd) | $(& $bool $r.NotifEnd) | **$($r.Verdict)** | $($r.Reason) |")
}
[void]$summary.Add('')
[void]$summary.Add('## Not performed')
[void]$summary.Add('')
[void]$summary.Add('- **LMK**: no mechanism was used to induce LMK. A memory trim is not an LMK test.')
if ($apiLevel -eq 29) {
    [void]$summary.Add('- **API 30+**: not performed on this run; pass -AllowApi30Plus on a newer device for a deliberate API 30+ run.')
}
else {
    [void]$summary.Add("- **API 34/35-specific**: this run is API $apiLevel; type enforcement (34+) and dataSync limits (35+) are only covered if this device is at that level.")
}
[void]$summary.Add('')
[void]$summary.Add('## Evidence')
[void]$summary.Add('')
[void]$summary.Add('Each case directory contains MANIFEST.md, snapshot-T0/T30/T<final>.txt and one PNG per snapshot.')
Write-TextFile -Path (Join-Path $OutDirFull 'SUMMARY.md') -Text ($summary -join "`n")

Write-Host ""
Write-Host ("{0,-11} {1,-7} {2,-8} {3,-7} {4,-7} {5,-6} {6}" -f 'case', 'appT0', 'appEnd', 'engEnd', 'fgsEnd', 'notif', 'verdict')
Write-Host ('-' * 78)
foreach ($r in $results) {
    Write-Host ("{0,-11} {1,-7} {2,-8} {3,-7} {4,-7} {5,-6} {6}" -f $r.Case, (& $bool $r.AppT0), (& $bool $r.AppEnd), (& $bool $r.EngineEnd), (& $bool $r.FgsEnd), (& $bool $r.NotifEnd), $r.Verdict)
}
Write-Host ""
Write-Host "NOT-PERFORMED: LMK (no mechanism used to induce LMK; trim is not LMK)"
if ($apiLevel -eq 29) {
    Write-Host "NOT-PERFORMED: API 30+ (this run is the API 29 baseline; pass -AllowApi30Plus on a newer device for a deliberate API 30+ run)"
} else {
    Write-Host "API $apiLevel run. API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level."
}
Write-Host ""
Write-Host "Evidence: $OutDirFull" -ForegroundColor Green
