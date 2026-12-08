# Gstar录屏 · iOS (V1.0.0)

五平台直播录制的 iOS 工程。**由于 iOS 系统限制与签名要求，本仓库不直接提供可安装的 IPA**，
而是提供完整、可直接编译的 Xcode 工程与一个「未签名 IPA 骨架」用于结构演示与源码分发。

## 目录结构

```
GstarRecorder.iOS/
├── GstarRecorder.xcodeproj/          # Xcode 工程（用 Xcode 打开即可编译）
├── GstarRecorder/                    # Swift 源码
│   ├── GstarRecorderApp.swift        # App 入口
│   ├── ContentView.swift             # SwiftUI 界面（支付宝蓝玻璃风）
│   ├── Models.swift                  # 数据模型
│   ├── HTTPClient.swift              # HTTP 客户端
│   ├── LivePlatforms.swift           # 五平台取流解析
│   ├── Recorder.swift                # 多房间并发录制编排 + 自动停止
│   ├── StreamDownloader.swift        # URLSession 拉流
│   ├── FLVRemuxer.swift / TSRemuxer.swift / MP4Muxer.swift  # 无损转 MP4
│   └── FileManager+Ext.swift         # 文件与历史记录
├── build_unsigned.sh                 # Mac 上一键编译导出 IPA
├── ExportOptions.plist               # 导出配置
├── Scripts/
│   ├── generate_pbxproj.py           # 重新生成 Xcode 工程文件
│   └── make_unsigned_ipa.py          # 构造未签名 IPA 骨架
└── Gstar录屏_iOS_V1.0.0_未签名骨架.ipa
```

## 编译出可安装的 IPA（在 Mac 上）

1. 安装 Xcode，并 `xcode-select -s /Applications/Xcode.app/Contents/Developer`。
2. 用 Xcode 打开 `GstarRecorder.xcodeproj`，在 Signing & Capabilities 里选择你的 Team。
3. 修改 `ExportOptions.plist` 的 `teamID` 为你的开发者团队 ID（或运行脚本时用 `DEVELOPMENT_TEAM` 环境变量）。
4. 执行：

```bash
DEVELOPMENT_TEAM=你的TEAMID bash build_unsigned.sh
```

5. 产出的 IPA 可用 AltStore / Sideloadly / 企业签名安装到真机。

## 未签名 IPA 骨架说明

`Gstar录屏_iOS_V1.0.0_未签名骨架.ipa` 是在 Linux 上构造的，**不含 Mach-O 可执行文件**，
无法安装或运行，仅用于：分发完整源码、演示 IPA 目录结构、供 Mac 上替换为真实编译产物。
ipa 内 `Payload/GstarRecorder.app/README_未签名说明.txt` 有详细说明。

## iOS 平台限制（重要）

- iOS 不允许第三方 App 长期在后台拉流录制：切到后台后系统可能暂停任务，无法像安卓那样长时间后台录制。
- 此类直播录制工具无法通过 App Store 审核，仅限个人自签名学习使用。
- 抖音、斗鱼需粘贴流地址直录（平台有浏览器签名校验）。

## 许可证

MIT
