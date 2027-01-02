$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { throw 'Set ANDROID_HOME to an Android SDK containing build-tools and d8.' }
$d8 = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'd8.bat' } | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $d8) { throw 'Android SDK build-tools d8.bat not found.' }
$work = Join-Path $root 'build/windows-receiver'
New-Item -ItemType Directory -Force "$work/classes", "$work/dex" | Out-Null
$sources = @(Get-ChildItem "$root/android/stubs", "$root/android/src" -Filter *.java -Recurse | ForEach-Object { $_.FullName })
& javac --release 8 -d "$work/classes" $sources
if ($LASTEXITCODE) { throw 'javac failed' }
$classes = @(Get-ChildItem "$work/classes/com/phoneaudio" -Filter *.class -Recurse | ForEach-Object { $_.FullName })
& $d8 --min-api 23 --output "$work/dex" $classes
if ($LASTEXITCODE) { throw 'd8 failed' }
Copy-Item "$work/dex/classes.dex" "$work/receiver.dex" -Force
