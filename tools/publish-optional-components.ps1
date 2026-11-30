<#
.SYNOPSIS
    把可选组件（r2 引擎、u2.jar、图标库）上传到 Gitee 与 GitHub 的 Release，供 ACS 首次使用时下载。

.DESCRIPTION
    这三个文件不随 APK 打包：应用在第一次用到时从 Release 下载（地址与钉住的 sha256 都在
    core/app 的 ReleaseAssets.java 里）。所以发布顺序必须是：

      1. 先发组件（本脚本）；
      2. 再发不带这些文件的 APK。

    反过来的话，新 APK 的用户第一次用反汇编、界面自动化或图标选择器时会下载失败。

    组件有任何更新都发一个新 tag（同时改 ReleaseAssets.RELEASE_TAG 与 sha256），不要覆盖旧
    附件——旧版 app 还钉着旧文件的 sha256。本脚本默认拒绝覆盖同名附件，确认要覆盖再加 -Replace。

    上传前会逐个核对文件的 sha256 与 ReleaseAssets.java 里钉住的值，并核对 tag；
    任何一个对不上就中止，不会上传半套。

.PARAMETER Tag
    Release 的 tag。必须与 ReleaseAssets.java 里的 RELEASE_TAG 一致。不存在会自动创建。

.PARAMETER Replace
    允许替换 Release 上已有的同名附件。

.PARAMETER GiteeRepo
    Gitee 仓库，形如 owner/repo。默认是 acs-lsp-mirror：主仓库 android-code-studio 的附件配额
    已被占满（2026-12-01 实测报「文件大小已超出仓库附件配额：1 GB」）。换仓库必须同步改
    ReleaseAssets.java 里的 Gitee 地址。

.PARAMETER Branch
    给新 Release 打 tag 用的分支。留空则用仓库的默认分支（主仓库是 dev，镜像仓库多是 master）。
    GitHub 侧留空同理。
    只传 Gitee（本机连不上 GitHub 时用）。之后可以单独补：
      gh release upload <tag> <文件...> --clobber -R 706412584/android-code-studio

.PARAMETER SkipGitee
    只传 GitHub（Gitee 仓库附件配额满了、还没决定放哪个仓库时用）。之后可以单独补：
      .\tools\publish-optional-components.ps1 -SkipGithub -GiteeRepo <owner/repo>
    两侧都传完之前不要发不带这些文件的 APK。

.PARAMETER DryRun
    只做核对并打印将要做什么，不实际上传。

.EXAMPLE
    .\tools\publish-optional-components.ps1 -DryRun
    .\tools\publish-optional-components.ps1 -SkipGithub

.NOTES
    Gitee 令牌：优先环境变量 GITEE_KEY，否则读 %USERPROFILE%\.gitee_token。
    GitHub 走 gh CLI（需要已登录）。令牌不会写入任何文件，也不会打印出来。

    r2 引擎包由 tools/r2-bundle/build.sh 生成；u2.jar 与 icons.zip 是从 APK 资源里移出来的
    原文件，首次发布时在 build/optional-components/ 下。
#>
[CmdletBinding()]
param(
    [string]$Tag = 'components-v1',
    [string]$Branch = '',
    [string]$GiteeRepo = 'wu-yongchengsvip_admin/acs-lsp-mirror',
    [string]$GithubRepo = '706412584/android-code-studio',
    [string]$ReleaseAssetsSource = 'core/app/src/main/java/com/tom/rv2ide/utils/ReleaseAssets.java',
    [string[]]$Files = @(
        'build/r2-bundle/dist/acs-r2-6.2.6-arm64-v8a.zip',
        'build/optional-components/u2.jar',
        'build/optional-components/icons.zip'
    ),
    [switch]$Replace,
    [switch]$SkipGitee,
    [switch]$SkipGithub,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$releaseNotes = 'AndroidCodeStudio 的可选组件：首次使用相关功能时由应用自动下载（r2 引擎 / u2.jar / 图标库）。'

# ---------- 读取 app 里钉住的值 ----------
if (-not (Test-Path $ReleaseAssetsSource)) {
    throw "找不到 $ReleaseAssetsSource（请在仓库根目录运行）"
}
$source = Get-Content $ReleaseAssetsSource -Raw
$pinnedTag = [regex]::Match($source, 'RELEASE_TAG = "([^"]+)"').Groups[1].Value
if ($pinnedTag -ne $Tag) {
    throw "tag 不一致：本脚本用 '$Tag'，$ReleaseAssetsSource 里钉的是 '$pinnedTag'。两边必须相同。"
}
$pinned = @{}
foreach ($m in [regex]::Matches($source, 'new Asset\("([^"]+)", "([0-9a-f]{64})"\)')) {
    $pinned[$m.Groups[1].Value] = $m.Groups[2].Value
}

# ---------- 核对本地文件 ----------
$upload = @()
foreach ($file in $Files) {
    if (-not (Test-Path $file)) { throw "找不到要上传的文件：$file" }
    $item = Get-Item $file
    $sha256 = (Get-FileHash $file -Algorithm SHA256).Hash.ToLower()
    if (-not $pinned.ContainsKey($item.Name)) {
        throw "$($item.Name) 在 $ReleaseAssetsSource 里没有登记，应用不会下载它。"
    }
    if ($pinned[$item.Name] -ne $sha256) {
        throw "$($item.Name) 的 sha256 与应用钉住的不一致：`n  文件 $($sha256)`n  应用 $($pinned[$item.Name])"
    }
    if ($item.Length -gt 100MB) {
        throw "$($item.Name) 超过 Gitee 的 100MB 单文件上限。"
    }
    $upload += [pscustomobject]@{ Path = $item.FullName; Name = $item.Name; Sha256 = $sha256; SizeMb = [math]::Round($item.Length / 1MB, 2) }
}

Write-Host "Tag       : $Tag"
foreach ($u in $upload) {
    Write-Host ("组件      : {0}  {1} MB  {2}" -f $u.Name, $u.SizeMb, $u.Sha256)
}
Write-Host ''

if ($DryRun) {
    Write-Host '[DryRun] 核对通过，不实际上传。'
    foreach ($u in $upload) {
        Write-Host "  https://gitee.com/$GiteeRepo/releases/download/$Tag/$($u.Name)"
        Write-Host "  https://github.com/$GithubRepo/releases/download/$Tag/$($u.Name)"
    }
    return
}

# ---------- Gitee ----------
function Get-GiteeToken {
    if ($env:GITEE_KEY) { return $env:GITEE_KEY.Trim() }
    $tokenPath = Join-Path $env:USERPROFILE '.gitee_token'
    if (Test-Path $tokenPath) { return (Get-Content $tokenPath -Raw).Trim() }
    $secure = Read-Host -Prompt 'Gitee 访问令牌' -AsSecureString
    return [Runtime.InteropServices.Marshal]::PtrToStringAuto(
        [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)).Trim()
}

function Publish-ToGitee {
    $token = Get-GiteeToken
    $api = "https://gitee.com/api/v5/repos/$GiteeRepo"
    $headers = @{ Authorization = "token $token" }

    # 附件端点用的是 release id，不是 tag。
    $releaseId = $null
    try {
        $releaseId = (Invoke-RestMethod -Uri "$api/releases/tags/$Tag" -Headers $headers -Method Get).id
        Write-Host "Gitee：Release 已存在（id=$releaseId）"
    }
    catch {
        Write-Host 'Gitee：创建 Release…'
        # 建 Release 时 Gitee 要在某个分支上打 tag：用仓库的默认分支，镜像仓库未必有 dev。
        $target = $Branch
        if (-not $target) { $target = (Invoke-RestMethod -Uri $api -Headers $headers -Method Get).default_branch }
        $body = @{ tag_name = $Tag; name = $Tag; body = $releaseNotes; target_commitish = $target } | ConvertTo-Json
        $releaseId = (Invoke-RestMethod -Uri "$api/releases" -Headers $headers -Method Post `
            -ContentType 'application/json' -Body $body).id
        Write-Host "Gitee：已创建（id=$releaseId）"
    }
    if (-not $releaseId) { throw '未能取得 Gitee release id。' }

    $existing = @()
    try {
        # 新建的 Release 没有附件时这里返回空数组。先落进变量再过管道：
        # 直接 @(Invoke-RestMethod …) 会把空数组当成一个元素，严格模式下读它的 name 会报错。
        $listed = Invoke-RestMethod -Uri "$api/releases/$releaseId/attach_files" -Headers $headers -Method Get
        $existing = @($listed | ForEach-Object { $_ })
    }
    catch {
        Write-Host "Gitee：读取附件列表失败（$($_.Exception.Message)），按没有附件处理。"
    }

    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if (-not $curl) { throw '需要 curl.exe（Windows 10+ 自带）。' }

    foreach ($u in $upload) {
        $same = $existing | Where-Object { $_.name -eq $u.Name }
        if ($same) {
            if (-not $Replace) { throw "Gitee 的 $Tag 上已有 $($u.Name)。旧版 app 钉着它的 sha256，不应覆盖；确认要覆盖请加 -Replace。" }
            foreach ($asset in $same) {
                Write-Host "Gitee：删除旧的 $($asset.name)（id=$($asset.id)）"
                Invoke-RestMethod -Uri "$api/releases/$releaseId/attach_files/$($asset.id)" -Headers $headers -Method Delete | Out-Null
            }
        }
        Write-Host "Gitee：上传 $($u.Name)（$($u.SizeMb) MB）…"
        # curl 而不是 Invoke-RestMethod：后者把整个文件读进内存再编码 multipart，大文件容易失败。
        # 令牌走表单字段：Gitee 的附件端点按表单里的 access_token 鉴权。
        $response = "$env:TEMP\gitee-upload-$($u.Name).json"
        & curl.exe -sS --http1.1 -X POST "$api/releases/$releaseId/attach_files" `
            -F "access_token=$token" -F "file=@$($u.Path)" -o $response -w "HTTP %{http_code}`n"
        if ($LASTEXITCODE -ne 0) { throw "curl 退出码 $LASTEXITCODE（$($u.Name)）" }
        $json = Get-Content $response -Raw
        # Gitee 成功时返回这个附件的 JSON（含 name）；出错时返回 {"message": ...}。
        $received = $null
        try { $received = ($json | ConvertFrom-Json).name } catch { $received = $null }
        if ($received -ne $u.Name) {
            throw "Gitee 没有确认收到 $($u.Name)，响应：$json"
        }
    }
    Write-Host "Gitee：完成。https://gitee.com/$GiteeRepo/releases/tag/$Tag"
}

# ---------- GitHub ----------
function Publish-ToGithub {
    if (-not (Get-Command gh -ErrorAction SilentlyContinue)) { throw '需要 gh CLI，或加 -SkipGithub 只传 Gitee。' }
    $assets = @()
    $exists = $true
    try {
        $release = gh release view $Tag -R $GithubRepo --json assets | ConvertFrom-Json
        if ($release.assets) {
            $assets = @($release.assets | ForEach-Object { $_.name })
        }
    }
    catch {
        $exists = $false
    }
    $paths = @($upload | ForEach-Object { $_.Path })
    if ($exists) {
        foreach ($u in $upload) {
            if ($assets -contains $u.Name -and -not $Replace) {
                throw "GitHub 的 $Tag 上已有 $($u.Name)。不应覆盖；确认要覆盖请加 -Replace。"
            }
        }
        gh release upload $Tag @paths --clobber -R $GithubRepo
    }
    else {
        Write-Host 'GitHub：创建 Release…'
        # --latest=false：这个 Release 里没有 APK，不能让它被当成「最新版本」。
        $target = @(); if ($Branch) { $target = @('--target', $Branch) }
        gh release create $Tag @paths @target --title $Tag --notes $releaseNotes --latest=false -R $GithubRepo
    }
    if ($LASTEXITCODE -ne 0) { throw "gh 退出码 $LASTEXITCODE" }
    Write-Host "GitHub：完成。https://github.com/$GithubRepo/releases/tag/$Tag"
}

if (-not $SkipGitee) { Publish-ToGitee }
if (-not $SkipGithub) { Publish-ToGithub }

Write-Host ''
Write-Host '全部完成。先用 curl -L 抽查一个下载地址，再发 APK。'
