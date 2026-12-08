# Gstar 录屏

五平台直播高画质录制工具，支持 B站 / 抖音 / 快手 / 斗鱼 / 虎牙，全平台开源。

## 核心功能

- **最高画质**：直取主播推流原始码流，H.264 + AAC 无损转封装 MP4，不二次编码。
- **真实时长**：时间戳校准，断流重连不再压缩时长。
- **多直播间并发**：多个不同平台直播间同时录制，独立状态 / 通知 / 保存。
- **直播源外部播放**：自动解析最高画质直播源，经本地代理一键投喂 VLC / MX Player 等播放器。
- **直播结束自动停**：检测主播下播自动保存。
- **扫码登录**（安卓）：免填 Cookie，历史主播一键重录。
- **前台保活**（安卓）：录制时常驻通知，防止被系统杀后台。

## 平台与版本

| 平台 | 交付物 | 说明 |
|------|--------|------|
| Android | 通用 / arm64 / x86 APK（v2.2.0） | 安卓 8.0+ |
| Windows | 单文件 exe（x64 / x86） | 支持 Win7 |
| macOS | DMG（Intel / M / 通用） | |
| Linux | deb / rpm / 自解压 .run | |
| iOS | Xcode 工程 + 未签名 IPA 骨架（V1.0.0） | 需 Mac 自签 |

## 代码仓库

- 安卓：`GstarRecorder/`
- 桌面内核（Go）：`GstarRecorder.Cross/`
- 桌面 GUI 与打包：`GstarRecorder.GUI/`
- iOS：`GstarRecorder.iOS/`
- 官网：`docs/` → https://gailv748.github.io/GstarRecorder/

## 构建

各目录内有对应的构建脚本：
- 安卓：`cd GstarRecorder && ./build_apk.sh <输出.apk> [abi]`
- 桌面：`cd GstarRecorder.GUI && python3 build_gui.py`
- iOS：在 Mac 上运行 `cd GstarRecorder.iOS && bash build_unsigned.sh`

## 许可证

MIT。请遵守各直播平台服务条款，仅供学习交流。
