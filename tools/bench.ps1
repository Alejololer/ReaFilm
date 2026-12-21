# Build, install, push a sample, run the GPU benchmark on the phone and pull the result.
#   .\tools\bench.ps1                 # synthetic night scene
#   .\tools\bench.ps1 -Name foto1     # samples\foto1.u16 + .json (from tools\dng2bayer.py)
#   .\tools\bench.ps1 -Name foto1 -Crystal -Runs 1   # Extra Pro, cristal por cristal (~1 min por pasada)
param([string]$Name = "synthetic", [int]$Runs = 6, [double]$Halo = 1.0, [double]$Grain = 1.0, [double]$Ev = 0.0, [double]$Color = 0.0, [double]$HaloSize = 1.0, [string]$Film = "portra400", [string]$Lab = "auto", [string]$Out = "", [switch]$NoBuild, [switch]$NoShort, [switch]$Crystal)
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$dev = "/sdcard/Android/data/dev.reafilm/files"
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"

if (-not $NoBuild) {
    & "$root\gradlew.bat" -p $root :app:assembleDebug -q --console=plain
    if ($LASTEXITCODE) { throw "build failed" }
    & $adb install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
}
& $adb shell mkdir -p $dev
& $adb push "$root\samples\$Name.u16" "$root\samples\$Name.json" "$dev/" | Out-Null
if (-not $NoShort -and (Test-Path "$root\samples\$Name.short.u16")) { & $adb push "$root\samples\$Name.short.u16" "$dev/" | Out-Null } else { & $adb shell rm -f "$dev/$Name.short.u16" }
& $adb shell rm -f "$dev/$Name.report.txt"
& $adb shell am force-stop dev.reafilm
& $adb logcat -c
& $adb shell am start -n dev.reafilm/.MainActivity --es input $Name --ei runs $Runs --ef halo $Halo --ef grain $Grain --ef ev $Ev --ef color $Color --ef halosize $HaloSize --es film $Film --es lab $Lab --ez crystal $(if ($Crystal) { "true" } else { "false" }) | Out-Null

# Wait for the report (or a crash) instead of a fixed sleep.
for ($i = 0; $i -lt $(if ($Crystal) { 240 * $Runs } else { 120 }); $i++) {
    Start-Sleep -Milliseconds 500
    $ok = & $adb shell "test -f $dev/$Name.report.txt && echo y"
    if ($ok -eq "y") { break }
    $err = & $adb logcat -d -s ReaFilm:E
    if ($err -match "fallo") { $err; throw "benchmark failed" }
}
& $adb shell cat "$dev/$Name.report.txt"
New-Item -ItemType Directory -Force "$root\samples\out" | Out-Null
if (-not $Out) { $Out = $Name }
& $adb pull "$dev/$Name.out.jpg" "$root\samples\out\$Out.jpg" | Out-Null
"JPEG: $root\samples\out\$Out.jpg"
