# 短剧后端（hongguo-web）启动脚本
#
# 为什么单独一个进程：短剧（红果）的播放地址要现场签名、视频还是 CENC 加密的，
# 解密必须由这个 Node 服务做；我们的 movie_service.py 只做代理（见 /drama/*）。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\drama-backend.ps1
# 端口：8787（被 movie_service 的 /drama/* 调用，设备不需要直连）

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$app = Join-Path $root "server\drama-backend"

# --- 1. 找一个 >= 22 的 node（node:sqlite 需要 22.x） ---
$candidates = @(
    (Join-Path $root ".tools\node-v22.13.0-win-x64\node.exe"),
    "C:\Program Files\nodejs\node.exe",
    (Join-Path $root ".tools\node\node.exe")
)
$node = $null
foreach ($c in $candidates) {
    if (Test-Path $c) {
        $v = (& $c -v) -replace "^v", ""
        if ([int]($v.Split(".")[0]) -ge 22) { $node = $c; break }
    }
}
if (-not $node) {
    Write-Host "找不到 Node 22+，请把 node-v22.13.0-win-x64 解压到 $root\.tools\"
    exit 1
}
Write-Host "node: $node"

# --- 2. 依赖（只有 axios） ---
$nm = Join-Path $app "server\node_modules"
if (-not (Test-Path (Join-Path $nm "axios"))) {
    $npm = Join-Path (Split-Path -Parent $node) "npm.cmd"
    Write-Host "首次运行，安装依赖…"
    Push-Location (Join-Path $app "server")
    & $npm install --omit=dev --no-audit --no-fund
    Pop-Location
}

# --- 3. 环境 ---
$env:PORT = "8787"
$env:DATA_DIR = Join-Path $root "drama-data"          # 账号/历史/设备号
$env:PLAYBACK_MONITOR = "0"                            # 关掉定时探针，省流量
if (-not (Test-Path $env:DATA_DIR)) { New-Item -ItemType Directory -Path $env:DATA_DIR | Out-Null }

Set-Location $app
Write-Host "短剧后端启动：http://0.0.0.0:8787"
& $node "server\index.mjs"
