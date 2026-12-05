param(
    [string]$HostAlias = "oracle-2",
    [int]$Port = 8095,
    [string]$HttpsDomain = ""
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $ProjectRoot "server"
$SetupScript = Join-Path $PSScriptRoot "setup_oracle2.sh"

# Load local-only HTTPS_DOMAIN if not passed explicitly
$LocalEnv = Join-Path $PSScriptRoot "deploy.local.env"
if (-not $HttpsDomain -and (Test-Path $LocalEnv)) {
    Get-Content $LocalEnv | ForEach-Object {
        if ($_ -match '^HTTPS_DOMAIN=(.+)$') { $HttpsDomain = $matches[1].Trim() }
    }
}

Write-Host "==> Uploading backend to $HostAlias (/opt/github-star-radar)..." -ForegroundColor Cyan
ssh $HostAlias "sudo mkdir -p /opt/github-star-radar/app /opt/github-star-radar/data && sudo chown -R `$USER:`$USER /opt/github-star-radar"
scp -r "$ServerDir\app\*" "${HostAlias}:/opt/github-star-radar/app/"
scp "$ServerDir\requirements.txt" "${HostAlias}:/opt/github-star-radar/requirements.txt"
scp "$ServerDir\.env.example" "${HostAlias}:/opt/github-star-radar/.env.example"
scp "$SetupScript" "${HostAlias}:/opt/github-star-radar/setup_oracle2.sh"

Write-Host "==> Installing services and HTTPS on $HostAlias..." -ForegroundColor Cyan
ssh $HostAlias "sed -i 's/\r$//' /opt/github-star-radar/setup_oracle2.sh && chmod +x /opt/github-star-radar/setup_oracle2.sh && PORT=$Port HTTPS_DOMAIN='$HttpsDomain' /opt/github-star-radar/setup_oracle2.sh"

Write-Host "==> Deploy finished!" -ForegroundColor Green
