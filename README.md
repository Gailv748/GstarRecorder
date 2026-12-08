# Gstar录屏

多平台直播录制工具。支持 **B站 / 抖音 / 快手 / 斗鱼 / 虎牙** 五平台，最高画质录制、无损转 MP4、多直播间同时录制、直播源一键推送到外部播放器。

> 本项目仅供个人学习与技术交流使用。请遵守各平台服务条款，尊重主播版权，勿用于商业用途或二次分发直播内容。

## 仓库结构

| 目录 | 内容 | 技术栈 |
|---|---|---|
| `android/` | 安卓 App（v2.2.0） | Java / aapt2 手工构建链 |
| `core/` | 跨平台录制内核 | Go 1.20（五平台取流 + FLV/TS→MP4 无损转封装） |
| `desktop/` | Windows / macOS / Linux 桌面版 | Go 启动器 + Java Swing 原生窗口 + 内置 JRE |
| `ios/` | iOS 工程（V1.0.0） | SwiftUI，需在 macOS + Xcode 下编译 |
| `docs/` | 官方网站源码 | 静态 HTML/CSS，GitHub Pages 从 `/docs` 发布 |
| `releases/` | 预编译产物 | 未签名 IPA 骨架（见下方说明） |

## 核心特性

- **五平台取流**：B站/快手/虎牙 自动解析房间；抖音/斗鱼 支持流地址直录
- **最高画质**：解析源流画质，无损 remux（FLV/HLS → MP4，H.264/AAC 不重编码）
- **时长准确**：墙钟时长校准，避免断流重连导致的时间戳压缩
- **直播结束自动停止**：查询平台开播状态 / 无数据超时判定，自动保存
- **多房间并发录制**：每个直播间独立线程、输出与状态
- **外部播放器**：本地流代理把带鉴权的源包装成普通地址，VLC/MX Player 可直接播放
- **安卓前台常驻通知**：防止录制中被系统杀后台

## 下载 / 安装

- **官网**：<https://gailv748.github.io/gstar-website/>（随本仓库 `docs/` 发布）
- **安卓 APK**：见 `releases/` 或在本地用 `android/build_apk.sh` 构建
- **桌面版**：Windows 单 exe / macOS DMG / Linux deb·rpm·run，用 `desktop/build_gui.py` 构建
- **iOS 未签名 IPA**：`releases/GstarRecorder_iOS_V1.0.0_unsigned.ipa`

## 关于 iOS 未签名 IPA

`releases/` 中的 IPA 是**未签名骨架包**，仅包含 IPA 目录结构、完整源码与配置说明，**不含已签名的 Mach-O 可执行文件，无法直接安装到 iPhone**。

原因：IPA 必须在 **macOS + Xcode** 环境下用 Apple 开发者证书签名才能生成可安装版本，本仓库在 Linux 环境构建，无法完成签名。

自行编译安装步骤（需一台 Mac）：

1. 用 Xcode 打开 `ios/GstarRecorder.xcodeproj`
2. 在 Signing & Capabilities 中选择你的 Apple ID 团队
3. 真机运行，或用 `ios/build_unsigned.sh` 导出 IPA 后经 AltStore / Sideloadly 自签名安装
4. iOS 系统限制第三方 App 长期后台拉流录制，此类工具无法通过 App Store 审核

## 本地构建

```bash
# Android（需 Android SDK）
cd android && ./build_apk.sh 输出.apk [arm64-v8a|x86]

# 桌面内核（需 Go 1.20）
cd core && ./build_all.sh

# 桌面 GUI 全家桶（需 Go 1.20 + JDK + JRE 缓存）
cd desktop && python3.11 build_gui.py

# iOS（需 macOS + Xcode）
cd ios && bash build_unsigned.sh
```

## 许可证

见 [LICENSE](LICENSE)。
