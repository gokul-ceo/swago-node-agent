param(
    [string]$CoordinatorUrl = $(if ($env:SWAGO_COORDINATOR_URL) { $env:SWAGO_COORDINATOR_URL } else { "https://bend.theswagostack.in" })
)

$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $Root
try {
    $JdkBin = $null
    if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\jpackage.exe")) {
        $JdkBin = "$env:JAVA_HOME\bin"
    } else {
        $found = Get-ChildItem "C:\Program Files\Java\*\bin\jpackage.exe" -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
        if ($found) {
            $JdkBin = $found.DirectoryName
        }
    }
    if (-not $JdkBin) {
        throw "jpackage.exe not found. Install JDK 21+ and set JAVA_HOME."
    }

    $Jlink = Join-Path $JdkBin "jlink.exe"
    $Jpackage = Join-Path $JdkBin "jpackage.exe"
    $AppVersion = if ($env:SWAGO_VERSION) { $env:SWAGO_VERSION.TrimStart("v") } else { "0.1.0" }
    $JpackageVersion = ($AppVersion -split "-")[0]
    $RawArch = if ($env:PROCESSOR_ARCHITECTURE) { $env:PROCESSOR_ARCHITECTURE.ToLowerInvariant() } else { "amd64" }
    $Arch = switch ($RawArch) {
        "arm64" { "arm64" }
        default { "x64" }
    }

    Write-Host "[1/4] Building shaded JAR and running tests (default coordinator: $CoordinatorUrl)..."
    mvn clean package "-Dshaded.name=swago-gpu-agent" "-Dcoordinator.url=$CoordinatorUrl"
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed" }

    $StageDir = Join-Path $Root "target\cli-input"
    $RuntimeDir = Join-Path $Root "target\cli-runtime"
    $DistDir = Join-Path $Root "dist"
    $AppDir = Join-Path $DistDir "swago-gpu-agent"
    $ArchiveName = "swago-gpu-agent-windows-$Arch.zip"
    $ArchivePath = Join-Path $DistDir $ArchiveName
    $ChecksumPath = "$ArchivePath.sha256"

    Remove-Item -Recurse -Force $StageDir, $RuntimeDir, $AppDir, $ArchivePath, $ChecksumPath -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force -Path $StageDir, $DistDir | Out-Null
    Copy-Item (Join-Path $Root "target\swago-gpu-agent.jar") (Join-Path $StageDir "swago-gpu-agent.jar")

    Write-Host "[2/4] Creating minimal embedded runtime with jlink..."
    & $Jlink `
        --add-modules java.base,java.net.http,java.management,jdk.management,java.logging,java.naming,java.xml,jdk.crypto.ec `
        --strip-debug `
        --no-man-pages `
        --no-header-files `
        --compress=zip-6 `
        --output $RuntimeDir
    if ($LASTEXITCODE -ne 0) { throw "jlink failed" }

    Write-Host "[3/4] Packaging native CLI binary with jpackage..."
    & $Jpackage `
        --type app-image `
        --name swago-gpu-agent `
        --app-version $JpackageVersion `
        --input $StageDir `
        --main-jar swago-gpu-agent.jar `
        --main-class com.tango.nodeagent.Main `
        --runtime-image $RuntimeDir `
        --win-console `
        --dest $DistDir
    if ($LASTEXITCODE -ne 0) { throw "jpackage failed" }

    Write-Host "[4/4] Creating distributable archive $ArchiveName..."
    Compress-Archive -Path $AppDir -DestinationPath $ArchivePath -CompressionLevel Optimal -Force
    $Hash = (Get-FileHash -Path $ArchivePath -Algorithm SHA256).Hash.ToLowerInvariant()
    Set-Content -Path $ChecksumPath -Value "$Hash  $ArchiveName" -NoNewline

    $ExePath = Join-Path $AppDir "swago-gpu-agent.exe"
    Write-Host ""
    Write-Host "Built standalone CLI:  $ExePath"
    Write-Host "Distributable archive: $ArchivePath"
    Write-Host "SHA256 checksum:       $ChecksumPath ($Hash)"
    Write-Host "Run .\install.ps1 to install 'swago-gpu-agent' onto your PATH."
} finally {
    Pop-Location
}
