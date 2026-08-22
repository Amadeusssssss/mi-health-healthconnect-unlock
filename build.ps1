# ============================================================================
# HCUnlock — LSPosed module for Mi Fitness (com.mi.health) Health Connect unlock
#
# Usage :  powershell -ExecutionPolicy Bypass -File build.ps1
# Output:  module\out\HCUnlock-v1.0.apk  (signed, ready to install)
#
# Toolchain: android-sdk\ (platform-35 + build-tools 35.0.0) + xposed-api-82.jar
# NOTE: keep this file ASCII-only so it parses on every Windows PowerShell.
# ============================================================================
$ErrorActionPreference = 'Stop'

$Repo   = Split-Path -Parent $MyInvocation.MyCommand.Path
$Module = Join-Path $Repo 'module'
$Out    = Join-Path $Module 'out'
$Sdk    = Join-Path $Repo 'android-sdk'
$Bt     = Join-Path $Sdk 'build-tools\35.0.0'
$Platform = Join-Path $Sdk 'platforms\android-35\android.jar'
$XposedApi = Join-Path $Repo 'toolchain\xposed-api-82.jar'
$KeyStore  = Join-Path $Repo 'keystore\hcunlock.keystore'
$KeyAlias  = 'hcunlock'
$KeyPass   = 'hcunlock123'
$Version   = '1.1.0'

function Assert-Exists([string]$Path, [string]$What) {
    if (-not (Test-Path $Path)) { throw "Missing $What : $Path" }
}

Assert-Exists $Platform 'Android platform android.jar'
Assert-Exists (Join-Path $Bt 'aapt2.exe') 'build-tools aapt2'
Assert-Exists (Join-Path $Bt 'd8.bat') 'build-tools d8'
Assert-Exists (Join-Path $Bt 'apksigner.bat') 'build-tools apksigner'
Assert-Exists (Join-Path $Bt 'zipalign.exe') 'build-tools zipalign'
Assert-Exists $XposedApi 'Xposed API jar'

# ---- 1. clean ----
Write-Host '[1/8] clean'
$Classes = Join-Path $Out 'classes'
$GenDir  = Join-Path $Out 'gen'
if (Test-Path $Out) {
    Get-ChildItem $Out -Force -ErrorAction SilentlyContinue |
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
}
New-Item -ItemType Directory -Force -Path $Classes | Out-Null
New-Item -ItemType Directory -Force -Path $GenDir  | Out-Null

# ---- 2. aapt2 compile resources -> flat zip ----
Write-Host '[2/8] aapt2 compile'
$ResDir = Join-Path $Module 'res'
$ResZip = Join-Path $Out 'compiled_res.zip'
if (Test-Path $ResDir) {
    & "$Bt\aapt2.exe" compile --dir $ResDir -o $ResZip
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }
}

# ---- 3. aapt2 link (manifest + assets + resources -> base apk, gen R.java) ----
Write-Host '[3/8] aapt2 link'
$Unsigned = Join-Path $Out 'unsigned.apk'
$linkArgs = @('-o', $Unsigned, '-I', $Platform,
    '--manifest', (Join-Path $Module 'AndroidManifest.xml'),
    '--java', $GenDir,
    '--auto-add-overlay',
    '-A', (Join-Path $Module 'assets'))
if (Test-Path $ResZip) { $linkArgs += @('-R', $ResZip) }
& "$Bt\aapt2.exe" link @linkArgs
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

# ---- 4. javac (module sources + generated R.java) -> .class ----
Write-Host '[4/8] javac'
$javaFiles = @(Get-ChildItem (Join-Path $Module 'src') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
$javaFiles += @(Get-ChildItem $GenDir -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
if (-not $javaFiles) { throw 'No Java sources found' }

& javac -source 8 -target 8 -bootclasspath $Platform -classpath $XposedApi -encoding UTF-8 -d $Classes $javaFiles
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

# ---- 5. d8 -> classes.dex ----
Write-Host '[5/8] d8'
$DexOut = Join-Path $Out 'dex'
New-Item -ItemType Directory -Force -Path $DexOut | Out-Null
$classFiles = Get-ChildItem $Classes -Recurse -Filter '*.class' | ForEach-Object { $_.FullName }
& cmd /c "`"$Bt\d8.bat`" --release --lib `"$Platform`" --classpath `"$XposedApi`" --min-api 21 --output `"$DexOut`" $($classFiles -join ' ')"
if (-not (Test-Path (Join-Path $DexOut 'classes.dex'))) { throw 'd8 did not produce classes.dex' }

# ---- 6. insert classes.dex ----
Write-Host '[6/8] add classes.dex'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($Unsigned, 'Update')
$entry = $zip.CreateEntry('classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
$writer = $entry.Open()
try {
    $bytes = [System.IO.File]::ReadAllBytes((Join-Path $DexOut 'classes.dex'))
    $writer.Write($bytes, 0, $bytes.Length)
} finally {
    $writer.Dispose(); $zip.Dispose()
}

# ---- 7. zipalign ----
Write-Host '[7/8] zipalign'
$Aligned = Join-Path $Out 'aligned.apk'
& cmd /c "`"$Bt\zipalign.exe`" -f 4 `"$Unsigned`" `"$Aligned`""
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

# ---- 8. keystore (first run) + sign ----
Write-Host '[8/8] apksigner'
if (-not (Test-Path $KeyStore)) {
    $keyDir = Split-Path -Parent $KeyStore
    if (-not (Test-Path $keyDir)) { New-Item -ItemType Directory -Force -Path $keyDir | Out-Null }
    $keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
    if (-not (Test-Path $keytool)) { $keytool = 'keytool' }
    & cmd /c "`"$keytool`" -genkeypair -keystore `"$KeyStore`" -alias $KeyAlias -keyalg RSA -keysize 2048 -validity 10950 -storepass $KeyPass -keypass $KeyPass -dname `"CN=HCUnlock,O=HCUnlock,C=CN`" 2>&1" | Out-Null
}
$Final = Join-Path $Out "HCUnlock-v$Version.apk"
& cmd /c "`"$Bt\apksigner.bat`" sign --ks `"$KeyStore`" --ks-key-alias $KeyAlias --ks-pass pass:$KeyPass --key-pass pass:$KeyPass --out `"$Final`" `"$Aligned`""
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }

& cmd /c "`"$Bt\apksigner.bat`" verify `"$Final`"" | Out-Null
Write-Host ''
Write-Host "BUILD OK: $Final  ($([math]::Round((Get-Item $Final).Length/1kb)) KB)"