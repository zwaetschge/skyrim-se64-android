<#
.SYNOPSIS
    Native Windows PowerShell entrypoint to build the Skyrim SE (GOG 1.6.1179.0) ARM64 Android APK.

.DESCRIPTION
    Runs the clean-room offline Docker build pipeline without requiring Git Bash or manual WSL2 commands.
    Requires Docker Desktop for Windows to be installed and running.

.EXAMPLE
    .\scripts\build-apk.ps1 -GogDir "C:\GOG Games\Skyrim Special Edition"

.EXAMPLE
    .\scripts\build-apk.ps1 -Lazy
#>
[CmdletBinding()]
param(
    [switch]$Lazy,

    [Parameter(Mandatory = $false, HelpMessage = "Folder containing your legally owned GOG SkyrimSE.exe (1.6.1179.0)")]
    [string]$GogDir = "",

    [string]$OutDir = "",
    [string]$WorkDir = "",
    [int]$Jobs = [Environment]::ProcessorCount,
    [string]$Image = "skyrim-se64-builder:latest",
    [string]$PullImage = "ghcr.io/zwaetschge/skyrim-se64-builder:latest",
    [ValidateSet("all", "deps", "sidecar", "esp", "java", "lift", "driver", "apk")]
    [string]$Stage = "all",
    [switch]$NoBuildImage,
    [switch]$LocalBuildImage,
    [string]$Version = "0.2.5-se64",
    [int]$VersionCode = 21,
    [string]$Keystore = "",
    [string]$KeyAlias = "androiddebugkey",
    [string]$KsPass = "pass:android",
    [string]$KeyPass = "pass:android"
)

$ErrorActionPreference = "Stop"
$PinnedExeSha256 = "9b0fc7880c4b12d436bfb59bcae64868f176dbc04010adbd9bc2ecb64bc8ed3f"

# Windows PowerShell 5.1 turns ANY stderr output from native executables into a
# terminating NativeCommandError when $ErrorActionPreference is "Stop".
# These helpers run docker.exe safely under Continue and check $LASTEXITCODE.
function Test-DockerCmd {
    param([string[]]$DockerArgs)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $null = & docker @DockerArgs 2>&1
        return ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $prev
    }
}

$script:LastDockerExitCode = 0

function Invoke-Docker {
    param([string[]]$DockerArgs)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        # Do NOT return a value from this function: in PowerShell, assigning the
        # return value of a function captures ALL stdout from `& docker` instead
        # of streaming it to the console!
        & docker @DockerArgs
        $script:LastDockerExitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
}

$Repo = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if ([string]::IsNullOrWhiteSpace($OutDir))  { $OutDir  = Join-Path $Repo "out" }
if ([string]::IsNullOrWhiteSpace($WorkDir)) { $WorkDir = Join-Path $Repo "work" }

# 1. Verify Docker Desktop is installed and running
$dockerCmd = Get-Command docker -ErrorAction SilentlyContinue
if (-not $dockerCmd) {
    $fallbackBin = "C:\Program Files\Docker\Docker\resources\bin\docker.exe"
    if (Test-Path $fallbackBin) {
        $env:PATH = "$env:PATH;C:\Program Files\Docker\Docker\resources\bin"
        $dockerCmd = Get-Command docker -ErrorAction SilentlyContinue
    }
}
if (-not $dockerCmd) {
    Write-Error @"
Docker was not found on your system.
Please install Docker Desktop for Windows from https://www.docker.com/products/docker-desktop/,
start Docker Desktop, reopen PowerShell, and re-run this script.
"@
    exit 2
}

if (-not (Test-DockerCmd @("info"))) {
    Write-Error "Docker is installed, but Docker Desktop is not running. Please start Docker Desktop, wait until it shows 'Running', and re-run this script."
    exit 2
}

# 2. Validate GOG SkyrimSE.exe (1.6.1179.0) (Expert mode only)
$Mode = if ($Lazy) { "lazy" } else { "expert" }
if (-not $Lazy) {
    if ([string]::IsNullOrWhiteSpace($GogDir)) {
        Write-Error "Please specify -GogDir ""C:\GOG Games\Skyrim Special Edition"" (or pass -Lazy for a clean-room JIT APK)."
        exit 2
    }
    $GogDir = $GogDir.Trim().Trim('"')
    if ((Test-Path $GogDir -PathType Leaf) -and ((Split-Path $GogDir -Leaf).ToLowerInvariant() -eq "skyrimse.exe")) {
        $GogDir = Split-Path $GogDir -Parent
    }
    if (-not (Test-Path $GogDir -PathType Container)) {
        Write-Error "GOG directory not found: $GogDir"
        exit 2
    }
    $GogDir = (Resolve-Path $GogDir).Path
    $ExePath = Join-Path $GogDir "SkyrimSE.exe"
    if (-not (Test-Path $ExePath -PathType Leaf)) {
        Write-Error "SkyrimSE.exe not found in: $GogDir (point -GogDir to the main game folder containing SkyrimSE.exe, not the Data\ subfolder)."
        exit 2
    }
    if (-not (Test-Path (Join-Path $GogDir "Skyrim_Default.ini") -PathType Leaf)) {
        Write-Error "Skyrim_Default.ini not found next to SkyrimSE.exe in: $GogDir"
        exit 2
    }

    Write-Host "==> [Host] Verifying GOG SkyrimSE.exe (1.6.1179.0) SHA-256..." -ForegroundColor Cyan
    $GotSha = (Get-FileHash -Algorithm SHA256 -Path $ExePath).Hash.ToLowerInvariant()
    if ($GotSha -ne $PinnedExeSha256) {
        Write-Error @"
SkyrimSE.exe SHA-256 mismatch!
  Expected (GOG 1.6.1179.0): $PinnedExeSha256
  Found:                     $GotSha
Only the unmodified GOG 1.6.1179.0 binary is supported (Steam 1.6.1170 will not match).
"@
        exit 2
    }
    Write-Host "    OK: $GotSha" -ForegroundColor Green
} else {
    Write-Host "==> [Host] Clean-room Lazy JIT APK mode (zero GOG input mounted)." -ForegroundColor Cyan
}

New-Item -ItemType Directory -Force -Path $OutDir, $WorkDir | Out-Null
$OutDir  = (Resolve-Path $OutDir).Path
$WorkDir = (Resolve-Path $WorkDir).Path

# 3. Pull prebuilt clean-room Docker builder image (or build locally if requested/unavailable)
$imgExists = Test-DockerCmd @("image", "inspect", $Image)

if (-not $LocalBuildImage -and -not $imgExists -and -not [string]::IsNullOrWhiteSpace($PullImage)) {
    Write-Host "==> [Host] Pulling prebuilt clean-room builder image ($PullImage)..." -ForegroundColor Cyan
    Invoke-Docker @("pull", $PullImage)
    if ($script:LastDockerExitCode -eq 0) {
        Invoke-Docker @("tag", $PullImage, $Image)
        if ($script:LastDockerExitCode -eq 0) {
            $imgExists = $true
            $NoBuildImage = $true
        }
    } else {
        Write-Host "    Pull unavailable; falling back to local Docker image build..." -ForegroundColor Yellow
    }
}

if ($LocalBuildImage -or (-not $imgExists)) {
    Write-Host "==> [Host] Building clean-room Docker builder image ($Image)..." -ForegroundColor Cyan
    Write-Host "    (First build downloads Android NDK/SDK, Rust, FFmpeg, and DXVK sources ~10-20 min; cached afterwards.)"
    Invoke-Docker @("build", "--progress=plain", "-f", (Join-Path $Repo "docker\Dockerfile.builder"), "-t", $Image, $Repo)
    if ($script:LastDockerExitCode -ne 0) {
        Write-Host "==> [Host] Docker image build failed (exit code $script:LastDockerExitCode)" -ForegroundColor Red
        exit $script:LastDockerExitCode
    }
}

# 4. Run offline isolated 8-stage SE64 ARM64 build
Write-Host "==> [Host] Running offline isolated SE64 ARM64 build (mode=$Mode, stage=$Stage, jobs=$Jobs)..." -ForegroundColor Cyan
if ($Lazy) {
    Write-Host "    (Clean-room Lazy JIT APK build: ~5-15 min on first run; cached in work\.)"
} else {
    Write-Host "    (Full AOT compile of ~230,000 functions takes ~1-3 hours on first run; cached in work\.)"
}

$dockerArgs = @(
    "run", "--rm", "--network", "none",
    "-v", "${Repo}:/repo:ro",
    "-v", "${WorkDir}:/work",
    "-v", "${OutDir}:/out"
)
if (-not $Lazy) {
    $dockerArgs += @("-v", "${GogDir}:/gog:ro")
}

if (-not [string]::IsNullOrWhiteSpace($Keystore)) {
    if (-not (Test-Path $Keystore -PathType Leaf)) {
        Write-Error "Keystore not found: $Keystore"
        exit 2
    }
    $KsAbs = (Resolve-Path $Keystore).Path
    $dockerArgs += @("-v", "${KsAbs}:/keystore.jks:ro")
}

$dockerArgs += @(
    "-e", "SE64_MODE=$Mode",
    "-e", "SE64_JOBS=$Jobs",
    "-e", "SE64_STAGE=$Stage",
    "-e", "SE64_VERSION_NAME=$Version",
    "-e", "SE64_VERSION_CODE=$VersionCode",
    "-e", "SE64_KEY_ALIAS=$KeyAlias",
    "-e", "SE64_KS_PASS=$KsPass",
    "-e", "SE64_KEY_PASS=$KeyPass",
    $Image,
    "-c", "tr -d '\r' < /repo/scripts/build-inside-docker.sh > /tmp/build-inside-docker.sh && exec /bin/bash /tmp/build-inside-docker.sh"
)

Invoke-Docker $dockerArgs
if ($script:LastDockerExitCode -ne 0) {
    Write-Host "==> [Host] Build failed with exit code $script:LastDockerExitCode" -ForegroundColor Red
    exit $script:LastDockerExitCode
}

Write-Host "==> Build finished! Artifacts in: $OutDir" -ForegroundColor Green
Get-ChildItem $OutDir | Format-Table Name, Length, LastWriteTime -AutoSize
