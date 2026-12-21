<#
.SYNOPSIS
Builds all CloudStream extensions locally and publishes *.cs3 + plugins.json
directly to the remote `builds` branch without using GitHub Actions.
#>
$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $repoRoot

if (-not $env:JAVA_HOME) {
    $jdk21 = Get-ChildItem "C:\Program Files\Eclipse Adoptium\jdk-21*" -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jdk21) { $env:JAVA_HOME = $jdk21.FullName }
}
if (-not $env:ANDROID_HOME) {
    $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $sdk) { $env:ANDROID_HOME = $sdk }
}
$env:GRADLE_OPTS = "-Djava.net.preferIPv4Stack=true"

Write-Host "==> Building extensions and plugins.json..." -ForegroundColor Cyan
& .\gradlew.bat make makePluginsJson --no-daemon
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }

$cs3Files = Get-ChildItem -Path $repoRoot -Recurse -Filter "*.cs3" | Where-Object { $_.FullName -match "\\build\\" }
$pluginsJson = Join-Path $repoRoot "build\plugins.json"
if (-not (Test-Path $pluginsJson) -or $cs3Files.Count -eq 0) {
    throw "Missing build outputs (plugins.json or *.cs3)"
}

$tmpDir = Join-Path $env:TEMP ("lelouchrepo-builds-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
try {
    $remoteUrl = (git remote get-url origin).Trim()
    foreach ($f in $cs3Files) {
        Copy-Item -Force $f.FullName (Join-Path $tmpDir $f.Name)
    }
    Copy-Item -Force $pluginsJson (Join-Path $tmpDir "plugins.json")

    Push-Location $tmpDir
    git init -b builds | Out-Null
    git config user.name "lelouchcodes11"
    git config user.email "lelouchcodes11@users.noreply.github.com"
    git add .
    git commit -m ("Publish extensions (" + (Get-Date -Format "yyyy-MM-dd HH:mm") + ")") | Out-Null
    git remote add origin $remoteUrl
    git push --force origin builds
    if ($LASTEXITCODE -ne 0) { throw "git push builds failed" }
    Pop-Location
    Write-Host "==> Published $($cs3Files.Count) extension(s) + plugins.json to origin/builds!" -ForegroundColor Green
} finally {
    if (Test-Path $tmpDir) { Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue }
}
