#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""构造一个「未签名 IPA 骨架」。

IPA 本质是 zip：Payload/GstarRecorder.app/ 内含 Info.plist + 可执行文件 + 资源。
本脚本在 Linux 上无法编译 Swift/Mach-O，因此产出的骨架 **不含可执行二进制**，
仅用于：① 分发完整 iOS 工程源码；② 演示 IPA 目录结构；③ 供 Mac 上替换为
真正编译产物。它 **无法直接安装到 iPhone**。

真正可安装的 IPA 请用 build_unsigned.sh 在 macOS + Xcode 上编译。
"""
import shutil
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "GstarRecorder"
OUT = ROOT / "Gstar录屏_iOS_V1.0.0_未签名骨架.ipa"
STAGE = ROOT / ".ipa_stage"
APP = STAGE / "Payload" / "GstarRecorder.app"

def main():
    if STAGE.exists():
        shutil.rmtree(STAGE)
    (APP / "Source").mkdir(parents=True)
    (APP / "Documents").mkdir(parents=True)

    # Info.plist（真实配置）
    shutil.copy2(SRC / "Info.plist", APP / "Info.plist")
    shutil.copy2(SRC / "GstarRecorder.entitlements", APP / "GstarRecorder.entitlements")

    # 全部 Swift 源码随包分发，便于审计与移植
    for f in sorted(SRC.glob("*.swift")):
        shutil.copy2(f, APP / "Source" / f.name)

    # 占位可执行文件：明确说明这不是 Mach-O
    (APP / "GstarRecorder").write_text(
        "#!/bin/sh\n"
        "# 占位文件：本 IPA 骨架不含 Mach-O 可执行文件，无法安装/运行。\n"
        "# 请在 macOS + Xcode 用 build_unsigned.sh 编译出真实二进制后替换本文件。\n",
        encoding="utf-8")

    # 包内说明
    (APP / "README_未签名说明.txt").write_text(
        "Gstar录屏 iOS V1.0.0 — 未签名 IPA 骨架\n"
        "========================================\n"
        "此包由 Linux 环境构造，包含完整 Swift 源码、Info.plist、Entitlements，\n"
        "但【不含 Mach-O 可执行文件】，因此无法安装到 iPhone、无法运行。\n\n"
        "如何得到真正可安装的 IPA：\n"
        "  1. 在 Mac 上用 Xcode 打开 GstarRecorder.xcodeproj；\n"
        "  2. 选择你的 Apple Developer Team，配置 Bundle ID 签名；\n"
        "  3. 运行 bash build_unsigned.sh 编译导出 IPA；\n"
        "  4. 用 AltStore / Sideloadly / 企业签名 安装到真机。\n\n"
        "iOS 平台限制：\n"
        "  · 系统不允许第三方 App 长期后台拉流录制，切后台后可能被暂停；\n"
        "  · 此类直播录制工具无法通过 App Store 审核，仅限个人自签使用。\n",
        encoding="utf-8")

    # 打 zip 并改为 .ipa
    if OUT.exists():
        OUT.unlink()
    with zipfile.ZipFile(OUT, "w", zipfile.ZIP_DEFLATED) as z:
        for p in sorted(STAGE.rglob("*")):
            if p.is_file():
                z.write(p, p.relative_to(STAGE).as_posix())

    shutil.rmtree(STAGE)
    print("已生成:", OUT)
    print("大小: %.1f KB" % (OUT.stat().st_size / 1024))
    with zipfile.ZipFile(OUT) as z:
        for n in z.namelist():
            print("  ", n)

if __name__ == "__main__":
    main()
