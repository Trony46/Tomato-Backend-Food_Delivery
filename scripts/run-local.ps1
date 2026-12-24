# Loads variables from .env (if present) and starts Tomato Live locally.
# Usage: .\scripts\run-local.ps1

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $projectRoot ".env"

if (Test-Path $envFile) {
    Get-Content $envFile | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
            $parts = $line.Split("=", 2)
            $key = $parts[0].Trim()
            $val = $parts[1].Trim()
            [Environment]::SetEnvironmentVariable($key, $val, "Process")
        }
    }
    Write-Host "Loaded environment from .env"
} else {
    Write-Warning "No .env file found. Copy .env.example to .env and fill in your credentials."
}

$env:JAVA_HOME = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Program Files\Java\jdk-20" }
$mvnCmd = Get-Command mvn -ErrorAction SilentlyContinue
$mvn = if ($mvnCmd) { $mvnCmd.Source } else { "C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2024.2.0.2\plugins\maven\lib\maven3\bin\mvn.cmd" }

& $mvn -f (Join-Path $projectRoot "pom.xml") spring-boot:run
