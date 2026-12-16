#Requires -Version 5.1
<#
.SYNOPSIS
  Issues an R37 debug fault to a running debug build.

.DESCRIPTION
  The fault bridge is debug-source-set only. Every command is allowlisted; the
  activity cannot read app data or execute arbitrary commands. This script
  fails loudly when adb cannot reach the component, so a denied injection can
  never be mistaken for a pass.

.EXAMPLE
  powershell -File tools/r37-fault.ps1 -Fault kill_engine
  powershell -File tools/r37-fault.ps1 -Fault arm_question_answer_crash
  powershell -File tools/r37-fault.ps1 -Fault arm_cancel_hang
  powershell -File tools/r37-fault.ps1 -Fault release_cancel_hang
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet(
        'kill_engine',
        'crash_app',
        'arm_question_answer_crash',
        'arm_permission_answer_crash',
        'arm_cancel_hang',
        'arm_cancel_fail',
        'release_cancel_hang',
        'arm_confirm_busy'
    )]
    [string]$Fault,
    [string]$Instance = "",
    [string]$Serial = "bbf8ca69"
)

$ErrorActionPreference = "Stop"
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$component = "com.crush.mobile/.debug.FaultBridgeActivity"

# NO -W here: measured 2026-12-15 on the API 29 Redmi while the app was
# streaming, `am start -W` of this instantly-finishing translucent bridge hung
# the adb shell for 256 s (and wedged the server for later commands). Plain
# `am start` returns in ~1.7 s and the activity runs; the script's output check
# accepts "Starting: Intent".
$args = @(
    "-s", $Serial, "shell", "am", "start",
    "-n", $component,
    "-a", "com.crush.mobile.FAULT",
    "--es", "fault", $Fault
)
if ($Instance) { $args += @("--es", "instance", $Instance) }

$out = (& $adb @args 2>&1 | Out-String).Trim()
if ($out -match 'Permission Denial|Error:|Exception|does not exist') {
    throw "R37 fault '$Fault' was denied: $out"
}
if ($out -notmatch 'Status: ok|Starting: Intent') {
    throw "R37 fault '$Fault' did not launch: $out"
}

Write-Output "R37 fault issued: $Fault"
Write-Output $out
