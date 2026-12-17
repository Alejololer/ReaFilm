# Phase 2b, one scene: pulls <Name>.dng/.jpg/_short.dng from the phone, renders the simulation (3 variants) and the
# reference filter for each film into samples\prueba2b\. Then: python tools\votar.py samples\prueba2b
#   .\tools\prueba2b.ps1 -Name foto_20261216_191500 -Escena farolas -Cat noche
param([Parameter(Mandatory)][string]$Name, [Parameter(Mandatory)][string]$Escena, [ValidateSet("dia", "noche")][string]$Cat,
      [string[]]$Films = @("portra400", "vision500t"), [switch]$Nulo)
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$dev = "/sdcard/Android/data/dev.reafilm/files"
$py = "$root\.venv\Scripts\python.exe"; $env:PYTHONIOENCODING = "utf-8"
$out = "$root\samples\prueba2b"; New-Item -ItemType Directory -Force $out | Out-Null

foreach ($f in "$Name.dng", "${Name}_short.dng", "$Name.jpg") {
    if (-not (Test-Path "$root\samples\raw\$f")) { & $adb pull "$dev/$f" "$root\samples\raw\" | Out-Null }
}
if (-not (Test-Path "$root\samples\$Name.json")) { & $py "$root\tools\dng2bayer.py" "$root\samples\raw\$Name.dng" "$root\samples" | Out-Null }

$cats = if (Test-Path "$out\escenas.json") { Get-Content "$out\escenas.json" -Raw | ConvertFrom-Json } else { [pscustomobject]@{} }
$cats | Add-Member -Force -NotePropertyName $Escena -NotePropertyValue $Cat
$cats | ConvertTo-Json | Set-Content -Encoding utf8 "$out\escenas.json"

$build = $true
foreach ($film in $Films) {
    foreach ($v in @(@(1, 1, "h1g1"), @(1, 0, "h1g0"), @(0, 0, "h0g0"))) {
        $a = @{ Name = $Name; Film = $film; Halo = $v[0]; Grain = $v[1]; Runs = 1; Out = "2b_${Name}_${film}_$($v[2])" }
        if (-not $build) { $a.NoBuild = $true }
        & "$PSScriptRoot\bench.ps1" @a | Out-Null; $build = $false
    }
    $s = "$root\samples\out\2b_${Name}_${film}"
    $extra = if ($Nulo) { @("--nulo") } else { @() }
    & $py "$root\tools\filtro.py" "$root\samples\raw\$Name.jpg" $film "${s}_h1g1.jpg" "${s}_h1g0.jpg" "${s}_h0g0.jpg" "$out\${Escena}__${film}__filtro.jpg" @extra
    Copy-Item "${s}_h1g1.jpg" "$out\${Escena}__${film}__sim.jpg"
}
