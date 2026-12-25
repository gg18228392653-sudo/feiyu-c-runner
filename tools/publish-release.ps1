[CmdletBinding()]
param(
    [string]$Repository = 'gg18228392653-sudo/feiyu-c-runner',
    [string]$Notes = '',
    [string]$GradleExe = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$gradleFile = Join-Path $root 'app/build.gradle'
$gradle = [IO.File]::ReadAllText($gradleFile)
$versionCode = [regex]::Match($gradle, '(?m)^\s*versionCode\s+(\d+)\s*$').Groups[1].Value
$versionName = [regex]::Match($gradle, "(?m)^\s*versionName\s+'([^']+)'\s*$").Groups[1].Value
if (-not $versionCode -or -not $versionName) { throw 'Could not read versionCode/versionName from app/build.gradle' }
$token = $env:GITHUB_TOKEN
if ([string]::IsNullOrWhiteSpace($token)) { throw 'Set GITHUB_TOKEN to a GitHub token with repository Contents write access.' }

$dirty = (& git -C $root status --porcelain) -join "`n"
if ($LASTEXITCODE -ne 0 -or $dirty.Trim().Length -gt 0) { throw 'Commit the release version and source changes before publishing.' }
$head = ((& git -C $root rev-parse HEAD) -join '').Trim()
$remoteLine = ((& git -C $root ls-remote origin refs/heads/main) -join '').Trim()
if ($LASTEXITCODE -ne 0 -or -not $remoteLine) { throw 'Could not read origin/main. Push the repository first.' }
$remoteHead = ($remoteLine -split '\s+')[0]
if ($head -ne $remoteHead) { throw 'Push the committed source to origin/main before publishing the release.' }

$runner = if ([string]::IsNullOrWhiteSpace($GradleExe)) { Join-Path $root 'gradlew.bat' } else { $GradleExe }
if (-not (Test-Path -LiteralPath $runner)) { throw "Gradle executable missing: $runner" }
Push-Location $root
try {
    # Gradle writes progress and JVM notices to stderr; keep those as output rather than terminating the publisher.
    $previousErrorAction = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $runner -p $root --no-daemon :app:assembleDebug 2>&1 | ForEach-Object { Write-Host "$_" } }
    finally { $ErrorActionPreference = $previousErrorAction }
    if ($LASTEXITCODE -ne 0) { throw 'Gradle assembleDebug failed.' }
} finally { Pop-Location }
$built = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path -LiteralPath $built)) { throw 'Built APK is missing.' }
if (-not $env:ANDROID_HOME) { throw 'ANDROID_HOME must point to an Android SDK with build-tools 34.0.0.' }
$apksigner = Join-Path $env:ANDROID_HOME 'build-tools\34.0.0\apksigner.bat'
if (-not (Test-Path -LiteralPath $apksigner)) { throw "apksigner not found: $apksigner" }
$signature = (& $apksigner verify --print-certs $built) -join "`n"
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
if ($signature -notmatch '8b7be4eb49572f431da37bfd88933c669b3e82d03cab98b33e2c69166351687b') {
    throw 'The APK is not signed with the Feiyu C update certificate. Use the existing signing keystore.'
}

$stage = Join-Path ([IO.Path]::GetTempPath()) ('feiyu-c-release-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null
$release = $null
try {
    $apk = Join-Path $stage 'feiyu-c.apk'
    Copy-Item -LiteralPath $built -Destination $apk
    $hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
    $checksum = Join-Path $stage 'sha256.txt'
    [IO.File]::WriteAllText($checksum, "$hash  feiyu-c.apk`n", [Text.UTF8Encoding]::new($false))
    $headers = @{
        Authorization = "Bearer $token"
        Accept = 'application/vnd.github+json'
        'X-GitHub-Api-Version' = '2022-11-28'
        'User-Agent' = 'FeiyuC-Release-Publisher'
    }
    $api = "https://api.github.com/repos/$Repository/releases"
    if ([string]::IsNullOrWhiteSpace($Notes)) {
        $Notes = "FeiyuC $versionName (versionCode $versionCode)`n`n- Android in-app update flow: detects GitHub Releases, downloads with SHA-256 verification, and opens the system installer."
    }
    $tag = "v$versionName-code$versionCode"
    $draftBody = @{ tag_name = $tag; target_commitish = 'main'; name = "FeiyuC $versionName"; body = $Notes; draft = $true; prerelease = $false } | ConvertTo-Json -Compress
    $release = Invoke-RestMethod -Method Post -Uri $api -Headers $headers -ContentType 'application/json' -Body ([Text.Encoding]::UTF8.GetBytes($draftBody)) -TimeoutSec 30
    foreach ($asset in @(@{ Path = $apk; Name = 'feiyu-c.apk' }, @{ Path = $checksum; Name = 'sha256.txt' })) {
        $upload = ($release.upload_url -replace '\{\?name,label\}', '') + '?name=' + $asset.Name
        $uploaded = Invoke-RestMethod -Method Post -Uri $upload -Headers $headers -ContentType 'application/octet-stream' -InFile $asset.Path -TimeoutSec 180
        if ($uploaded.size -ne (Get-Item -LiteralPath $asset.Path).Length) { throw "Uploaded asset size mismatch: $($asset.Name)" }
    }
    $publish = Invoke-RestMethod -Method Patch -Uri "$api/$($release.id)" -Headers $headers -ContentType 'application/json' -Body ([Text.Encoding]::UTF8.GetBytes('{"draft":false}')) -TimeoutSec 30
    Write-Output "Release=$($publish.html_url)"
    Write-Output "Tag=$tag"
    Write-Output "SHA256=$hash"
    $release = $null
} finally {
    if ($release) {
        try { Invoke-RestMethod -Method Delete -Uri "https://api.github.com/repos/$Repository/releases/$($release.id)" -Headers $headers -TimeoutSec 30 | Out-Null } catch {}
    }
    if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
}
