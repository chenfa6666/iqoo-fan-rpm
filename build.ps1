# =============================================================================
# build.ps1 -- Windows 本地构建（不依赖 Android Studio / Gradle）
#   aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner
#
#   用法:
#     .\build.ps1                       # 默认 versionCode=1, versionName=1.0.0
#     .\build.ps1 -VersionCode 10005 -VersionName 1.0.5
#
# 依赖: work\tools\jdk17\  和  work\tools\api-82.jar
# =============================================================================
param(
    [string]$Root = 'C:\Users\Chen\Desktop\iqoo15ULTR',
    [string]$VersionCode = '1',
    [string]$VersionName = '1.0.0'
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$Proj       = Join-Path $Root 'FanRpmConsole'
$Tools      = Join-Path $Root 'work\tools'
$JdkHome    = Join-Path $Tools 'jdk17'
$BuildTools = 'C:\Android\Sdk\build-tools\34.0.0'
$Platform   = 'C:\Android\Sdk\platforms\android-34\android.jar'
$XposedJar  = Join-Path $Tools 'api-82.jar'
$Out        = Join-Path $Root 'work\build'

$env:JAVA_HOME = $JdkHome
$env:PATH = "$JdkHome\bin;$BuildTools;$env:PATH"

function Step($msg) { Write-Host ""; Write-Host "=== $msg ===" -ForegroundColor Cyan }
function Check($path, $name) {
    if (-not (Test-Path $path)) { throw "Missing $name : $path" }
}

Step 'Step 0 - env check'
Check "$JdkHome\bin\javac.exe" 'JDK'
Check "$BuildTools\aapt2.exe"  'aapt2'
Check $Platform                'android.jar'
Check $XposedJar               'api-82.jar'

New-Item -ItemType Directory -Force -Path $Out, "$Out\gen", "$Out\classes", "$Out\dex" | Out-Null
Remove-Item "$Out\classes\*" -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item "$Out\dex\*"     -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item "$Out\gen\*"     -Recurse -Force -ErrorAction SilentlyContinue

$srcDir   = Join-Path $Proj 'app\src\main'
$resDir   = Join-Path $srcDir 'res'
$manifest = Join-Path $srcDir 'AndroidManifest.xml'
$assets   = Join-Path $srcDir 'assets'
$javaDir  = Join-Path $srcDir 'java'

Write-Host "  versionName=$VersionName  versionCode=$VersionCode"

Step 'Step 1 - aapt2 compile'
$resZip = Join-Path $Out 'res.zip'
& "$BuildTools\aapt2.exe" compile --dir $resDir -o $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

Step 'Step 2 - aapt2 link (inject version)'
$baseApk = Join-Path $Out 'base.apk'
# 注意: AndroidManifest.xml 里不能写 versionCode/versionName，
#       否则会覆盖这里的注入值
& "$BuildTools\aapt2.exe" link `
    -o $baseApk `
    -I $Platform `
    --manifest $manifest `
    --java "$Out\gen" `
    --min-sdk-version 29 `
    --target-sdk-version 34 `
    --version-code $VersionCode `
    --version-name $VersionName `
    --auto-add-overlay `
    $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Step 'Step 3 - add assets'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($baseApk, 'Update')
try {
    Get-ChildItem $assets -File | ForEach-Object {
        $entryName = "assets/$($_.Name)"
        $old = $zip.GetEntry($entryName)
        if ($old) { $old.Delete() }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $entryName) | Out-Null
        Write-Host "  + $entryName"
    }
} finally { $zip.Dispose() }

Step 'Step 4 - javac'
$sources = @()
$sources += Get-ChildItem $javaDir -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem "$Out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Write-Host "  sources: $($sources.Count)"

$argFile = Join-Path $Out 'sources.txt'
$sources | Set-Content -Path $argFile -Encoding ascii

$eap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& "$JdkHome\bin\javac.exe" `
    -encoding UTF-8 `
    -source 8 -target 8 `
    -bootclasspath $Platform `
    -classpath $XposedJar `
    -d "$Out\classes" `
    "@$argFile" 2>&1 | Out-Null
$ErrorActionPreference = $eap
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Step 'Step 5 - d8'
$classFiles = @(Get-ChildItem "$Out\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName })
Write-Host "  classes: $($classFiles.Count)"

& "$BuildTools\d8.bat" `
    --release `
    --lib $Platform `
    --min-api 29 `
    --output "$Out\dex" `
    $classFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

$dexFile = Join-Path $Out 'dex\classes.dex'
Check $dexFile 'classes.dex'
Write-Host "  dex size: $((Get-Item $dexFile).Length)"

Step 'Step 6 - merge apk'
$unsigned = Join-Path $Out 'unsigned.apk'
Copy-Item $baseApk $unsigned -Force
$zip = [System.IO.Compression.ZipFile]::Open($unsigned, 'Update')
try {
    $old = $zip.GetEntry('classes.dex')
    if ($old) { $old.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $dexFile, 'classes.dex') | Out-Null
} finally { $zip.Dispose() }
Write-Host '  dex written'

Step 'Step 7 - zipalign'
$aligned = Join-Path $Out 'aligned.apk'
& "$BuildTools\zipalign.exe" -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

Step 'Step 8 - apksigner (v1 + v2)'
$ks = Join-Path $Tools 'fanrpm.jks'
if (-not (Test-Path $ks)) {
    $eap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & "$JdkHome\bin\keytool.exe" -genkeypair `
        -keystore $ks -alias fanrpm `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass android -keypass android `
        -dname "CN=FanRpm, OU=Dev, O=Local, L=NA, S=NA, C=CN" 2>&1 | Out-Null
    $ErrorActionPreference = $eap
    if (-not (Test-Path $ks)) { throw 'keytool failed' }
    Write-Host "  keystore created"
}

$signed = Join-Path $Root "控制台风扇转速-v$VersionName.apk"
$eap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& "$BuildTools\apksigner.bat" sign `
    --ks $ks `
    --ks-pass pass:android `
    --key-pass pass:android `
    --ks-key-alias fanrpm `
    --min-sdk-version 29 `
    --v1-signing-enabled true `
    --v2-signing-enabled true `
    --out $signed `
    $aligned 2>&1 | Out-Null
$ErrorActionPreference = $eap
if (-not (Test-Path $signed)) { throw 'apksigner failed' }

Step 'Done'
Get-Item $signed | Select-Object FullName, Length | Format-List
& "$BuildTools\aapt2.exe" dump badging $signed 2>&1 | Select-String '^package:' | Select-Object -First 1
