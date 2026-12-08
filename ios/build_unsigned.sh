#!/bin/bash
# ============================================================
# Gstar录屏 iOS 一键编译脚本（必须在 macOS + Xcode 上运行）
# 产出：未签名（或开发签名）的可安装 IPA
# 用法：
#   1) 用 Xcode 打开 GstarRecorder.xcodeproj，选好 Team 与 Bundle ID
#   2) 或在下方配置 DEVELOPMENT_TEAM 后直接运行本脚本
#   bash build_unsigned.sh
# ============================================================
set -euo pipefail

PROJECT="GstarRecorder.xcodeproj"
SCHEME="GstarRecorder"
CONFIG="Release"
TEAM="${DEVELOPMENT_TEAM:-TEAMID}"
OUT_DIR="$(pwd)/build/ipa"

echo "==> 环境检查"
if ! command -v xcodebuild >/dev/null 2>&1; then
  echo "错误：未找到 xcodebuild，请在 macOS 安装 Xcode 并 xcode-select -s 指向它。" >&2
  exit 1
fi
xcodebuild -version

mkdir -p "$OUT_DIR"
ARCHIVE="$OUT_DIR/GstarRecorder.xcarchive"
IPA_DIR="$OUT_DIR/unsigned"

echo "==> 清理旧产物"
rm -rf "$ARCHIVE" "$IPA_DIR"
mkdir -p "$IPA_DIR"

echo "==> 编译归档（GENERATE_INFOPLIST_FILE + 手动签名）"
xcodebuild archive \
  -project "$PROJECT" \
  -scheme "$SCHEME" \
  -configuration "$CONFIG" \
  -archivePath "$ARCHIVE" \
  -destination "generic/platform=iOS" \
  DEVELOPMENT_TEAM="$TEAM" \
  CODE_SIGN_STYLE=Manual \
  CODE_SIGNING_ALLOWED=YES \
  SWIFT_VERSION=5.0 \
  | tee "$OUT_DIR/archive.log"

echo "==> 导出未签名 IPA（method=development）"
PLIST="ExportOptions.plist"
# 把 teamID 替换为实际值
sed "s/TEAMID/$TEAM/g" "$PLIST" > "$IPA_DIR/ExportOptions.plist"

xcodebuild -exportArchive \
  -archivePath "$ARCHIVE" \
  -exportPath "$IPA_DIR" \
  -exportOptionsPlist "$IPA_DIR/ExportOptions.plist" \
  | tee "$OUT_DIR/export.log"

echo "==> 完成，产物在："
ls -lh "$IPA_DIR"/*.ipa 2>/dev/null || true
echo
echo "说明："
echo "  · 若要完全无签名的 IPA，把 ExportOptions.plist 的 method 改为 ad-hoc，"
echo "    并将 CODE_SIGNING_ALLOWED=NO 重新 archive。"
echo "  · 未签名 / ad-hoc IPA 只能通过 AltStore、Sideloadly、企业分发等方式安装，"
echo "    无法直接上架 App Store，也无法双击安装。"
