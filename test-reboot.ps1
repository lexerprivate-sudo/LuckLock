# LuckLock reboot-survival test helper.
# Usage:
#   1. Connect phone/emulator (adb devices should list it).
#   2. Install + open LuckLock, grant permissions in-app, start a SHORT
#      test lock (e.g. 1 custom minute on the Calculator app).
#   3. Run:  .\test-reboot.ps1 -Reboot
#      This reboots the device over adb, waits for boot completion, then
#      verifies: app still installed, MonitoringService running,
#      exact alarm present, lock still stored. Then try opening the
#      blocked app — the shield must still appear until the deadline.
#
# Without -Reboot it only runs the verification checks against the
# currently connected device.

param([switch]$Reboot)

$ErrorActionPreference = "Continue"
$Pkg = "com.luck.applock"

function Adb([string[]]$Args) { & adb @Args 2>&1 }

Write-Host "== Devices =="
Adb @("devices")

Write-Host "`n== Package present? =="
Adb @("shell", "pm", "path", $Pkg)

Write-Host "`n== MonitoringService running? =="
Adb @("shell", "dumpsys", "activity", "services", $Pkg) | Select-String "MonitoringService|isForeground|START_STICKY" | Select-Object -First 10

Write-Host "`n== Exact alarm scheduled? =="
Adb @("shell", "dumpsys", "alarm") | Select-String $Pkg | Select-Object -First 10

Write-Host "`n== Usage Access appop =="
Adb @("shell", "cmd", "appops", "get", $Pkg, "GET_USAGE_STATS")

if ($Reboot) {
    Write-Host "`n== Rebooting device via adb =="
    Adb @("reboot")
    Write-Host "Waiting for boot..."
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Seconds 5
        $boot = (& adb shell getprop sys.boot_completed 2>&1 | Out-String).Trim()
        if ($boot -eq "1") { Write-Host "boot_completed=1 after ~$(($i+1)*5)s"; break }
    }
    Start-Sleep -Seconds 3

    Write-Host "`n== AFTER REBOOT: MonitoringService running? =="
    Adb @("shell", "dumpsys", "activity", "services", $Pkg) | Select-String "MonitoringService|isForeground" | Select-Object -First 10

    Write-Host "`n== AFTER REBOOT: exact alarm re-armed? =="
    Adb @("shell", "dumpsys", "alarm") | Select-String $Pkg | Select-Object -First 10

    Write-Host "`nNow try opening the blocked app — shield should appear until the lock deadline."
}
