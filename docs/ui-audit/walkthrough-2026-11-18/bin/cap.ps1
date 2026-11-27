param(
  [Parameter(Mandatory=$true)][string]$Name   # e.g. "01-home"
)
$ErrorActionPreference = "Continue"
$dev = "10.0.0.207:38233"
$base = "E:\FlipAccounting-AI\docs\ui-audit\walkthrough-2026-11-18"

# make sure the device is awake + unlocked
$awake = adb -s $dev shell "dumpsys power | grep mWakefulness=" 2>$null
if ($awake -notmatch "Awake") {
  adb -s $dev shell "input keyevent KEYCODE_WAKEUP" 2>$null | Out-Null
  Start-Sleep -Milliseconds 700
  adb -s $dev shell "wm dismiss-keyguard" 2>$null | Out-Null
  Start-Sleep -Milliseconds 700
}

adb -s $dev shell screencap -p /sdcard/_w.png 2>$null | Out-Null
adb -s $dev pull /sdcard/_w.png "$base\screenshots\$Name.png" 2>&1 | Out-Null
adb -s $dev shell uiautomator dump /sdcard/_d.xml 2>$null | Out-Null
adb -s $dev pull /sdcard/_d.xml "$base\dumps\$Name.xml" 2>&1 | Out-Null
adb -s $dev shell "rm -f /sdcard/_w.png /sdcard/_d.xml" 2>$null | Out-Null

$png = Get-Item "$base\screenshots\$Name.png" -ErrorAction SilentlyContinue
$xml = Get-Item "$base\dumps\$Name.xml" -ErrorAction SilentlyContinue
$pngKb = 0; if ($png) { $pngKb = [math]::Round($png.Length/1KB) }
$ps = "(empty screen? possibly a non-UI layer)"
if ($xml) { $ps = "$([math]::Round($xml.Length/1KB))KB" }
Write-Output ("cap {0}: png={1}KB xml={2}" -f $Name, $pngKb, $ps)
