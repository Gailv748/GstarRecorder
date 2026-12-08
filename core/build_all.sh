#!/usr/bin/env bash
# Gstar 录屏 桌面版：纯 Go 标准库交叉编译（零 CGO），一次生成全平台产物。
# Windows 用 Go 1.20.14 —— 官方最后一个支持 Windows 7 / 8 / Server 2008 的版本。
set -euo pipefail
cd "$(dirname "$0")"

GO=/opt/go1.20/bin/go
[ -x "$GO" ] || GO="$(command -v go)"
export GOROOT=/opt/go1.20 GOCACHE=/tmp/gocache120 GOPATH=/tmp/gopath120
export GOENV=off GOTOOLCHAIN=local CGO_ENABLED=0

OUT="/workspace/Gstar录屏_桌面版"
BUILD="$OUT/.build"
rm -rf "$BUILD" && mkdir -p "$BUILD"
echo "Go: $($GO version)"

build() {
  local os=$1 arch=$2 name=$3
  echo "[编译] $os/$arch -> $name"
  GOOS=$os GOARCH=$arch "$GO" build -trimpath -ldflags "-s -w" -o "$BUILD/$name" .
}

build windows amd64 "GstarRecorder.exe"
build windows 386   "GstarRecorder_x86.exe"
build darwin  amd64 "GstarRecorder_intel"
build darwin  arm64 "GstarRecorder_apple"
build linux   amd64 "GstarRecorder_linux_x64"
build linux   arm64 "GstarRecorder_linux_arm64"

echo "[合成] macOS universal (Intel + Apple Silicon)"
python3.11 fat_macho.py \
  "$BUILD/GstarRecorder_intel" "$BUILD/GstarRecorder_apple" \
  "$BUILD/GstarRecorder_universal"

cat > "$BUILD/START.txt" <<'TXT'
Gstar 录屏 · 桌面版
========================================
启动：双击本程序。程序会启动本机服务并自动打开浏览器操作界面。
      界面地址：http://127.0.0.1:17890
      Windows 会先出现一个控制台窗口，请勿关闭它；
      关闭该窗口（或按 Ctrl+C）即退出程序。
      macOS / Linux 在终端里 ./GstarRecorder 启动，Ctrl+C 退出。

保存位置：默认 ~/Videos/Gstar录屏，可在界面「输出设置」里改成任意文件夹。
配置文件：程序同目录 GstarData/config.json（目录不可写时自动放到系统配置目录）。

五平台：
  B站 / 快手 / 虎牙 —— 填房间号或直播间链接，自动取最高画质线路
  抖音 / 斗鱼 —— 平台有浏览器签名校验，请在「流地址直录」粘贴
                  浏览器 F12 → Network 复制的 .flv / .m3u8 地址（原画质）

录制完成自动生成 MP4：无损容器重封装，不重编码，画质与原流一致。
说明：仅支持 H.264 + AAC 流；H.265 / fMP4 会保留原始文件不转换。
      所有请求只发往对应平台官方接口与 CDN，不经过任何第三方服务器。
TXT

pack() {
  local zipname=$1 bin=$2 inner=$3
  local d="$BUILD/pack_${zipname}"
  rm -rf "$d" && mkdir -p "$d"
  cp "$BUILD/$bin" "$d/$inner"
  cp "$BUILD/START.txt" "$d/START.txt"
  (cd "$d" && zip -q -9 -r "$OUT/$zipname" .)
  echo "[打包] $zipname  $(du -h "$OUT/$zipname" | cut -f1)"
}

pack "Gstar录屏_Windows_x64_Win7.zip"      "GstarRecorder.exe"          "GstarRecorder.exe"
pack "Gstar录屏_Windows_x86_Win7.zip"      "GstarRecorder_x86.exe"      "GstarRecorder.exe"
pack "Gstar录屏_macOS_Intel.zip"           "GstarRecorder_intel"        "GstarRecorder"
pack "Gstar录屏_macOS_M系列.zip"            "GstarRecorder_apple"        "GstarRecorder"
pack "Gstar录屏_macOS_通用版.zip"           "GstarRecorder_universal"    "GstarRecorder"
pack "Gstar录屏_Linux_x64.zip"             "GstarRecorder_linux_x64"    "GstarRecorder"
pack "Gstar录屏_Linux_arm64.zip"           "GstarRecorder_linux_arm64"  "GstarRecorder"

echo
echo "=== 产物 ==="
ls -lh "$OUT"/*.zip
echo
echo "=== 架构校验 ==="
file "$BUILD"/GstarRecorder* | sed 's|.*/.build/||'
