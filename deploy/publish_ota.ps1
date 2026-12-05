param(
    [Parameter(Mandatory=$true)][string]$ApkPath,
    [Parameter(Mandatory=$true)][int]$VersionCode,
    [Parameter(Mandatory=$true)][string]$VersionName,
    [string]$ReleaseNotes = "常规功能优化与体验改进",
    [string]$Owner = "boyazz",
    [string]$Repo = "github-star-radar"
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $ApkPath)) {
    throw "APK file not found: $ApkPath"
}

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$apkItem = Get-Item $ApkPath
$apkName = $apkItem.Name
$fileSize = $apkItem.Length
$sha256 = (Get-FileHash -Algorithm SHA256 -Path $ApkPath).Hash.ToLowerInvariant()
$publishedAt = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
$tag = "v$VersionName"

# 1. Write ota/latest.json into project repo
$otaDir = Join-Path $ProjectRoot "ota"
New-Item -ItemType Directory -Force -Path $otaDir | Out-Null
$payloadObj = [ordered]@{
    versionCode   = $VersionCode
    versionName   = $VersionName
    apkFileName   = $apkName
    sha256        = $sha256
    fileSizeBytes = $fileSize
    releaseNotes  = $ReleaseNotes
    publishedAt   = $publishedAt
    mandatory     = $false
}
$payloadJson = $payloadObj | ConvertTo-Json -Depth 4
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText((Join-Path $otaDir "latest.json"), $payloadJson, $utf8NoBom)

# 2. Commit latest.json & push main + tag to GitHub / Gitee / GitCode
Write-Host "[1/2] Syncing main & tag $tag to GitHub / Gitee / GitCode..." -ForegroundColor Cyan
git -C $ProjectRoot add ota/latest.json
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
git -C $ProjectRoot diff --cached --quiet
$hasDiff = ($LASTEXITCODE -ne 0)
$ErrorActionPreference = $prevEap
if ($hasDiff) {
    git -C $ProjectRoot commit -m "Release $tag (Build $VersionCode)" | Out-Null
}
git -C $ProjectRoot tag -f $tag

$remotes = @(
    @{ Name = "origin";  Url = "https://github.com/$Owner/$Repo.git" },
    @{ Name = "gitee";   Url = "https://gitee.com/$Owner/$Repo.git" },
    @{ Name = "gitcode"; Url = "https://gitcode.com/$Owner/$Repo.git" }
)
foreach ($r in $remotes) {
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    git -C $ProjectRoot remote set-url $r.Name $r.Url 2>$null | Out-Null
    if ($LASTEXITCODE -ne 0) {
        git -C $ProjectRoot remote add $r.Name $r.Url | Out-Null
    }
    Write-Host "  -> Pushing to $($r.Name)..."
    git -C $ProjectRoot push -u $r.Name main
    git -C $ProjectRoot push $r.Name "refs/tags/$tag" --force
    $ErrorActionPreference = $prevEap
}

# 3. Publish Releases + APK attachments across all 3 platforms
Write-Host "[2/2] Publishing Release $tag & APK attachment to 3 platforms..." -ForegroundColor Cyan

# GitHub
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
gh release view $tag --repo "$Owner/$Repo" 2>$null | Out-Null
$ghExists = ($LASTEXITCODE -eq 0)
$ErrorActionPreference = $prevEap
if ($ghExists) {
    gh release upload $tag $ApkPath --repo "$Owner/$Repo" --clobber
    gh release edit $tag --repo "$Owner/$Repo" --title "GitHub Star Radar $tag" --notes $ReleaseNotes
} else {
    gh release create $tag $ApkPath --repo "$Owner/$Repo" --title "GitHub Star Radar $tag" --notes $ReleaseNotes
}
Write-Host "  -> GitHub Release $tag uploaded."

# Gitee
$geCredOut = ("protocol=https`nhost=gitee.com`n`n") | git credential fill 2>$null
$geTok = ""
foreach ($line in $geCredOut) {
    if ($line -match '^password=(.*)$') { $geTok = $matches[1].Trim() }
}
if ($geTok) {
    $geApiBase = "https://gitee.com/api/v5/repos/$Owner/$Repo"
    $geTokEsc = [uri]::EscapeDataString($geTok)
    $geExisting = $null
    try {
        $geRels = Invoke-RestMethod -Uri "$geApiBase/releases?access_token=$geTokEsc" -TimeoutSec 15
        $geExisting = $geRels | Where-Object { $_.tag_name -eq $tag } | Select-Object -First 1
    } catch {}
    if (-not $geExisting) {
        $geBody = [System.Text.Encoding]::UTF8.GetBytes((@{
            access_token     = $geTok
            tag_name         = $tag
            name             = "GitHub Star Radar $tag"
            body             = $ReleaseNotes
            target_commitish = "main"
            prerelease       = $false
        } | ConvertTo-Json -Depth 3))
        $geExisting = Invoke-RestMethod -Uri "$geApiBase/releases" -Method Post -ContentType "application/json; charset=utf-8" -Body $geBody -TimeoutSec 15
    }
    if ($geExisting -and $geExisting.id) {
        curl.exe --noproxy "*" -sS -X POST -F "access_token=$geTok" -F "file=@$ApkPath" "$geApiBase/releases/$($geExisting.id)/attach_files" | Out-Null
        Write-Host "  -> Gitee Release $tag uploaded."
    }
}

# GitCode
$gcCredOut = ("protocol=https`nhost=gitcode.com`n`n") | git credential fill 2>$null
$gcTok = ""
foreach ($line in $gcCredOut) {
    if ($line -match '^password=(.*)$') { $gcTok = $matches[1].Trim() }
}
if ($gcTok) {
    $gcApiBase = "https://api.gitcode.com/api/v5/repos/$Owner/$Repo"
    $gcHeaders = @{ "PRIVATE-TOKEN" = $gcTok }
    $gcTokEsc = [uri]::EscapeDataString($gcTok)
    $gcExisting = $null
    try {
        $gcRels = Invoke-RestMethod -Uri "$gcApiBase/releases?access_token=$gcTokEsc" -Headers $gcHeaders -TimeoutSec 15
        $gcExisting = $gcRels | Where-Object { $_.tag_name -eq $tag } | Select-Object -First 1
    } catch {}
    $gcBody = [System.Text.Encoding]::UTF8.GetBytes((@{
        tag_name         = $tag
        name             = "GitHub Star Radar $tag"
        body             = $ReleaseNotes
        target_commitish = "main"
        prerelease       = $false
    } | ConvertTo-Json -Depth 3))
    if ($gcExisting) {
        try {
            Invoke-RestMethod -Uri "$gcApiBase/releases/$tag?access_token=$gcTokEsc" -Method Patch -Headers $gcHeaders -ContentType "application/json; charset=utf-8" -Body $gcBody -TimeoutSec 15 | Out-Null
        } catch {}
    } else {
        Invoke-RestMethod -Uri "$gcApiBase/releases?access_token=$gcTokEsc" -Method Post -Headers $gcHeaders -ContentType "application/json; charset=utf-8" -Body $gcBody -TimeoutSec 15 | Out-Null
    }
    $upInfo = Invoke-RestMethod -Uri "$gcApiBase/releases/$tag/upload_url?file_name=$([uri]::EscapeDataString($apkName))&access_token=$gcTokEsc" -Method Get -Headers $gcHeaders -TimeoutSec 15
    $putHeaders = @{}
    $putContentType = "application/vnd.android.package-archive"
    foreach ($prop in $upInfo.headers.PSObject.Properties) {
        if ($prop.Name -ieq "Content-Type") { $putContentType = $prop.Value } else { $putHeaders[$prop.Name] = $prop.Value }
    }
    Invoke-WebRequest -Uri $upInfo.url -Method Put -InFile $ApkPath -Headers $putHeaders -ContentType $putContentType -UseBasicParsing -TimeoutSec 120 | Out-Null
    Write-Host "  -> GitCode Release $tag uploaded."
}

Write-Host "==> Syncing latest.json to oracle-1 download page (/var/www/radar/latest.json)..." -ForegroundColor Cyan
try {
    scp (Join-Path $otaDir "latest.json") "oracle-1:/var/www/radar/latest.json" | Out-Null
    Write-Host "  -> oracle-1 download page manifest updated."
} catch {
    Write-Warning "Failed to sync latest.json to oracle-1: $($_.Exception.Message)"
}

Write-Host "==> All 3 platforms published! SHA-256: $sha256" -ForegroundColor Green
