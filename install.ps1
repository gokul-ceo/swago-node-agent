$ErrorActionPreference = "Stop"

$InstallDir = if ($env:SWAGO_INSTALL_DIR) { $env:SWAGO_INSTALL_DIR } else { Join-Path $env:LOCALAPPDATA "swago-gpu-agent" }
$DefaultDownloadBaseUrl = "https://github.com/gokul-ceo/swago-node-agent/releases/latest/download"
$DownloadBaseUrl = $env:SWAGO_DOWNLOAD_BASE_URL
$GithubRepo = $env:SWAGO_GITHUB_REPO
$Version = $env:SWAGO_VERSION

$RawArch = if ($env:PROCESSOR_ARCHITECTURE) { $env:PROCESSOR_ARCHITECTURE.ToLowerInvariant() } else { "amd64" }
$Arch = switch ($RawArch) {
    "arm64" { "arm64" }
    default { "x64" }
}
$ArchiveName = "swago-gpu-agent-windows-$Arch.zip"

$ScriptDir = $null
if ($MyInvocation -and $MyInvocation.MyCommand -and $MyInvocation.MyCommand.Path) {
    $ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
}
$LocalDist = if ($ScriptDir) { Join-Path $ScriptDir "dist\swago-gpu-agent" } else { $null }
$UseLocal = (-not $DownloadBaseUrl) -and (-not $GithubRepo) -and $LocalDist -and (Test-Path (Join-Path $LocalDist "swago-gpu-agent.exe"))

if ($UseLocal) {
    Write-Host "Installing swago-gpu-agent from local build: $LocalDist"
    if (Test-Path $InstallDir) {
        Remove-Item -Recurse -Force $InstallDir
    }
    Copy-Item -Recurse -Force $LocalDist $InstallDir
} else {
    if (-not $DownloadBaseUrl) {
        if ($GithubRepo) {
            if ($GithubRepo -notmatch "^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$") {
                throw "Invalid SWAGO_GITHUB_REPO format '$GithubRepo' (expected owner/repo)."
            }
            if ($Version) {
                if ($Version -notmatch "^v?[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$") {
                    throw "Invalid SWAGO_VERSION format '$Version'."
                }
                $DownloadBaseUrl = "https://github.com/$GithubRepo/releases/download/$Version"
            } else {
                $DownloadBaseUrl = "https://github.com/$GithubRepo/releases/latest/download"
            }
        } elseif ($ScriptDir -and (Test-Path (Join-Path $ScriptDir "build-cli.ps1"))) {
            Write-Host "No local build found; building locally via build-cli.ps1..."
            & (Join-Path $ScriptDir "build-cli.ps1")
            if (Test-Path $InstallDir) {
                Remove-Item -Recurse -Force $InstallDir
            }
            Copy-Item -Recurse -Force $LocalDist $InstallDir
            $DownloadBaseUrl = $null
        } else {
            $DownloadBaseUrl = $DefaultDownloadBaseUrl
        }
    }

    if ($DownloadBaseUrl) {
        if ($DownloadBaseUrl -match "^https://") {
            # TLS-secured download URL
        } elseif ($DownloadBaseUrl -match "^http://") {
            if ($env:SWAGO_ALLOW_INSECURE_HTTP -ne "1") {
                throw "Refusing insecure HTTP download URL '$DownloadBaseUrl'. Use https:// (or set SWAGO_ALLOW_INSECURE_HTTP=1 for local dev only)."
            }
            Write-Warning "Allowing insecure HTTP download because SWAGO_ALLOW_INSECURE_HTTP=1 is set."
        } else {
            throw "Invalid SWAGO_DOWNLOAD_BASE_URL '$DownloadBaseUrl' (must start with https://)."
        }

        $BaseTrimmed = $DownloadBaseUrl.TrimEnd("/")
        $ArchiveUrl = "$BaseTrimmed/$ArchiveName"
        $ChecksumUrl = "$ArchiveUrl.sha256"

        $TempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("swago-gpu-agent-install-" + [Guid]::NewGuid().ToString("N"))
        $ZipPath = Join-Path $TempRoot $ArchiveName
        $ExtractDir = Join-Path $TempRoot "extract"
        New-Item -ItemType Directory -Force -Path $TempRoot, $ExtractDir | Out-Null

        try {
            Write-Host "Downloading $ArchiveUrl ..."
            $TlsProtocols = [Net.SecurityProtocolType]::Tls12
            if ([Enum]::GetNames([Net.SecurityProtocolType]) -contains "Tls13") {
                $TlsProtocols = $TlsProtocols -bor [Net.SecurityProtocolType]::Tls13
            }
            [Net.ServicePointManager]::SecurityProtocol = $TlsProtocols
            Invoke-WebRequest -Uri $ArchiveUrl -OutFile $ZipPath -UseBasicParsing

            $ChecksumVerified = $false
            try {
                $ChecksumResp = Invoke-WebRequest -Uri $ChecksumUrl -UseBasicParsing
                $RawChecksum = if ($ChecksumResp.Content -is [byte[]]) {
                    [System.Text.Encoding]::UTF8.GetString($ChecksumResp.Content)
                } else {
                    [string]$ChecksumResp.Content
                }
                $ExpectedLine = $RawChecksum.Trim()
                $ExpectedHash = ($ExpectedLine -split "\s+")[0].ToLowerInvariant()
                if ($ExpectedHash -notmatch "^[0-9a-f]{64}$") {
                    throw "Invalid SHA-256 checksum format from $ChecksumUrl"
                }
                $ActualHash = (Get-FileHash -Path $ZipPath -Algorithm SHA256).Hash.ToLowerInvariant()
                if ($ActualHash -ne $ExpectedHash) {
                    throw "SHA-256 verification failed: expected $ExpectedHash but got $ActualHash"
                }
                $ChecksumVerified = $true
                Write-Host "Verified SHA-256 checksum."
            } catch {
                if ($_.Exception.Message -like "SHA-256 verification failed*" -or $_.Exception.Message -like "Invalid SHA-256*") {
                    throw
                }
                if ($env:SWAGO_ALLOW_INSECURE_NO_CHECKSUM -ne "1") {
                    throw "Failed to fetch SHA-256 checksum from $ChecksumUrl. Set SWAGO_ALLOW_INSECURE_NO_CHECKSUM=1 to bypass (not recommended)."
                }
                Write-Warning "Skipping SHA-256 checksum verification because SWAGO_ALLOW_INSECURE_NO_CHECKSUM=1 is set."
            }

            Write-Host "Extracting archive..."
            Expand-Archive -Path $ZipPath -DestinationPath $ExtractDir -Force
            $ExtractedApp = Join-Path $ExtractDir "swago-gpu-agent"
            if (-not (Test-Path (Join-Path $ExtractedApp "swago-gpu-agent.exe"))) {
                $FoundExe = Get-ChildItem -Path $ExtractDir -Filter "swago-gpu-agent.exe" -Recurse | Select-Object -First 1
                if (-not $FoundExe) {
                    throw "Downloaded archive does not contain swago-gpu-agent.exe"
                }
                $ExtractedApp = $FoundExe.DirectoryName
            }

            if (Test-Path $InstallDir) {
                Remove-Item -Recurse -Force $InstallDir
            }
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $InstallDir) | Out-Null
            Move-Item -Path $ExtractedApp -Destination $InstallDir
        } finally {
            Remove-Item -Recurse -Force $TempRoot -ErrorAction SilentlyContinue
        }
    }
}

$UserPath = [Environment]::GetEnvironmentVariable("Path", "User")
$PathEntries = if ($UserPath) { $UserPath -split ";" | Where-Object { $_ -ne "" } } else { @() }
if ($PathEntries -notcontains $InstallDir) {
    $NewPath = ($PathEntries + $InstallDir) -join ";"
    [Environment]::SetEnvironmentVariable("Path", $NewPath, "User")
    Write-Host "Added $InstallDir to your User PATH (open a new terminal if needed)."
}

$env:Path = "$InstallDir;$env:Path"
$InstalledExe = Join-Path $InstallDir "swago-gpu-agent.exe"
$InstalledVersion = (& $InstalledExe version)

Write-Host ""
Write-Host "Installed $InstalledVersion to $InstallDir"
Write-Host ""
Write-Host "Quick start (just like ngrok):"
Write-Host "  swago-gpu-agent config add-authtoken <YOUR_API_KEY>"
Write-Host "  swago-gpu-agent start"
Write-Host "  swago-gpu-agent start -D          (with debug logs)"
Write-Host "  swago-gpu-agent service install   (run automatically in background)"
