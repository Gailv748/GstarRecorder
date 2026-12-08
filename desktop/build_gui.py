#!/usr/bin/env python3.11
"""Gstar录屏 桌面原生窗口版：生成 Linux / macOS DMG / Windows 单文件 exe + 全平台合集。

架构：Swing 原生窗口（GstarUI.jar）→ 本机 HTTP → Go 录制内核。
内置 Zulu JRE 8，用户无需安装 Java；全程不打开浏览器。
macOS 用 DMG 安装盘，Windows 只出免安装单 exe（自释放绿色版），
Linux 出 deb / rpm 系统安装包 + 跨发行版自解压 .run + 免安装 zip。
"""
import glob
import os
import shutil
import subprocess
import sys
import tarfile
import time
import zipfile

import linux_pkg

ROOT = '/workspace/GstarRecorder.Cross'
GUI = '/workspace/GstarRecorder.GUI'
TOP = '/workspace'
OUT = TOP + '/Gstar录屏_桌面版'
WORK = '/tmp/gstar_build'
JRES = '/tmp/jres'
GO = '/opt/go1.20/bin/go'
FAT = ROOT + '/fat_macho.py'
ICON_PNG = ROOT + '/../GstarRecorder/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png'
ICON_ICO = '/tmp/gstar.ico'
JAR = GUI + '/GstarUI.jar'
DMG = GUI + '/make_dmg.py'

BASE_ENV = dict(os.environ)
BASE_ENV.update(GOROOT='/opt/go1.20', GOCACHE='/tmp/gocache120',
                GOPATH='/tmp/gopath120', GOENV='off',
                GOTOOLCHAIN='local', CGO_ENABLED='0')


def run(cmd, cwd=None, env=None):
    subprocess.run(cmd, check=True, cwd=cwd, env=env or BASE_ENV,
                   stdout=subprocess.DEVNULL)


def log(*a):
    print('[%s]' % time.strftime('%H:%M:%S'), *a, flush=True)


# ---------------------------------------------------------------- 编译
TARGETS = {
    'win_x64': ('windows', 'amd64', True),
    'win_x86': ('windows', '386', True),
    'mac_x64': ('darwin', 'amd64', False),
    'mac_arm': ('darwin', 'arm64', False),
    'lin_x64': ('linux', 'amd64', False),
    'lin_arm': ('linux', 'arm64', False),
}


def compile_all():
    log('编译内核与启动器（Go 1.20.14，CGO=0）')
    shutil.rmtree(WORK, ignore_errors=True)
    os.makedirs(WORK + '/bin', exist_ok=True)
    for key, (goos, goarch, gui_sub) in TARGETS.items():
        env = dict(BASE_ENV)
        env['GOOS'], env['GOARCH'] = goos, goarch
        ld = '-s -w' + (' -H=windowsgui' if gui_sub else '')
        run([GO, 'build', '-trimpath', '-ldflags', ld,
             '-o', '%s/bin/kernel_%s' % (WORK, key), '.'], cwd=ROOT, env=env)
        run([GO, 'build', '-trimpath', '-ldflags', ld,
             '-o', '%s/bin/launcher_%s' % (WORK, key), '.'], cwd=GUI + '/launcher', env=env)
        log('  %s 内核 + 启动器 OK' % key)
    # macOS 通用二进制
    for what in ('kernel', 'launcher'):
        run(['python3.11', FAT,
             '%s/bin/%s_mac_x64' % (WORK, what),
             '%s/bin/%s_mac_arm' % (WORK, what),
             '%s/bin/%s_mac_uni' % (WORK, what)])
    log('  macOS universal 内核 + 启动器 OK')

    # Java 8 窗口
    cls = GUI + '/build/classes'
    shutil.rmtree(cls, ignore_errors=True)
    os.makedirs(cls)
    subprocess.run(['javac', '--release', '8', '-encoding', 'UTF-8',
                    '-d', cls, GUI + '/src/GstarUI.java'], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    mf = GUI + '/build/MANIFEST.MF'
    open(mf, 'w').write('Main-Class: GstarUI\n')
    subprocess.run(['jar', 'cfm', JAR, mf, '-C', cls, '.'], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    log('  GstarUI.jar 编译 OK (%.0f KB)' % (os.path.getsize(JAR) / 1024))


# ---------------------------------------------------------------- JRE
def unpack_runtime(jre_key, dst):
    """解压 Zulu JRE，把其顶层目录整体复制成 dst（macOS 保留 Contents/Home 结构）。"""
    pkg = '%s/%s.pkg' % (JRES, jre_key)
    tmp = '%s/jretmp_%s' % (WORK, jre_key)
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(tmp)
    if jre_key.startswith('win_'):
        subprocess.run(['unzip', '-q', '-o', pkg, '-d', tmp], check=True)
    else:
        with tarfile.open(pkg) as f:
            f.extractall(tmp)
    tops = [d for d in glob.glob(tmp + '/*') if os.path.isdir(d)]
    if not tops:
        raise RuntimeError('JRE 解压异常: ' + jre_key)
    src = tops[0]
    shutil.rmtree(dst, ignore_errors=True)
    shutil.copytree(src, dst, symlinks=True)
    shutil.rmtree(tmp, ignore_errors=True)
    java = None
    for p in (dst + '/bin/java', dst + '/bin/javaw.exe', dst + '/Contents/Home/bin/java'):
        if os.path.exists(p):
            java = p
            break
    if not java:
        raise RuntimeError('找不到 java: ' + dst)
    for p in glob.glob(dst + '/bin/*') + glob.glob(dst + '/Contents/Home/bin/*'):
        if os.path.isfile(p) and not os.access(p, os.X_OK):
            os.chmod(p, 0o755)
    log('    runtime <- %s' % jre_key)


# ---------------------------------------------------------------- 说明文本
WIN_NOTE = """Gstar 录屏 · 桌面原生窗口版  [Windows 单文件版 · 支持 Win7]
========================================================
【重要】本版本是原生图形界面，双击 exe 直接出现应用窗口，
        不会打开浏览器，也不需要你安装 Java —— 运行时已内置在 exe 里。

启动：双击 Gstar录屏_单文件版_Windows_x64_Win7.exe
      （32 位 Windows 用 _x86_ 那个；不确定就选 x64）。
      首次运行（或升级后第一次运行）会自动把内置运行时释放到
      %LOCALAPPDATA%\\Gstar录屏，之后双击秒开。
      不写系统注册表、不弹 UAC、不需要管理员权限。
      窗口内填房间号 → 点「开始录制」；录完点「停止并保存」。
      关闭窗口会自动停止录制并退出后台内核，不留残留进程。

释放后的文件（在 %LOCALAPPDATA%\\Gstar录屏，可整个目录删除）：
  Gstar录屏.exe     窗口启动器
  GstarRecorder.exe 录制内核（后台无窗口，不弹黑框）
  GstarUI.jar       界面程序
  runtime/          内置 Java 运行时（Zulu 8，无需安装）
  GstarData/        配置、录制记录、日志（自动生成）

【版本】Go 1.20.14 静态编译 + Zulu JRE 8，支持
        Windows 7 / 8 / 8.1 / 10 / 11（x64 包装 64 位系统，x86 包装 32 位系统）。
        两个 exe 功能完全相同，只是 CPU 架构不同，装错换另一个即可。

五平台：
  B站 / 快手 / 虎牙 —— 填房间号或直播间链接，自动取最高画质线路
                      B站原画 / 蓝光需扫码或填 Cookie 登录态
  抖音 / 斗鱼 —— 平台有浏览器签名校验，请在「流地址」粘贴
                浏览器 F12 → Network 复制的 .flv / .m3u8 地址（原画质）

录制完成自动生成 MP4：无损容器重封装，不重编码，画质与原流一致。
仅支持 H.264 + AAC 流；H.265 / fMP4 会保留原始文件不转换。
所有请求只发往对应平台官方接口与 CDN，不经过任何第三方服务器。
"""

MAC_NOTE = """Gstar 录屏 · 桌面原生窗口版  [macOS · DMG 安装盘]
========================================================
【重要】本版本是原生图形界面，不跳浏览器、不需要你安装 Java，
        运行时已内置在 App 里。

安装：双击 .dmg 挂载出安装盘 → 把「Gstar录屏」拖到「Applications」
      （应用程序）文件夹即可；也可以直接在安装盘里双击打开使用。
      首次打开若被 Gatekeeper 拦截：右键 App →「打开」，或在终端执行
        xattr -dr com.apple.quarantine "/Applications/Gstar录屏.app"

选哪个 dmg：
  Intel 芯片 Mac          → Gstar录屏_macOS_Intel.dmg
  Apple Silicon M 系列 Mac → Gstar录屏_macOS_M系列.dmg
  不确定，或两种机器都要用 → Gstar录屏_macOS_通用版.dmg
                             （内置 x86_64 + arm64 双架构，系统自动选择）
  三个镜像里的 App 功能完全一样，任选其一，不必都装。
  要求：Intel 版 macOS 10.13+；M 系列 / 通用版 macOS 11+。

窗口内填房间号 → 点「开始录制」；关闭窗口自动停止录制。
配置文件与录制记录在 .app 同目录的 GstarData/（不可写时自动放系统配置目录）。

五平台：B站 / 快手 / 虎牙 自动取流；抖音 / 斗鱼 粘贴流地址直录。
录制完成自动转 MP4（无损重封装，不重编码）。
所有请求只发往对应平台官方接口与 CDN，不经过任何第三方服务器。
"""

# Linux 说明覆盖 deb / rpm / .run / zip 四种用法（文案由 linux_pkg 统一维护）
LIN_NOTE = linux_pkg.LIN_PKG_NOTE

INFO_PLIST = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>Gstar录屏</string>
  <key>CFBundleDisplayName</key><string>Gstar录屏</string>
  <key>CFBundleExecutable</key><string>Gstar录屏</string>
  <key>CFBundleIdentifier</key><string>com.gstar.recorder.desktop</string>
  <key>CFBundleVersion</key><string>2.1.0</string>
  <key>CFBundleShortVersionString</key><string>2.1.0</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSMinimumSystemVersion</key><string>10.13</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>LSUIElement</key><false/>
</dict>
</plist>
"""


def common_files(d, note):
    shutil.copy2(JAR, d + '/GstarUI.jar')
    shutil.copy2(ICON_PNG, d + '/gstar.png')
    open(d + '/使用说明.txt', 'w', encoding='utf-8-sig').write(note)


def assemble_win(dest, key, note):
    d = dest + '/Gstar录屏'
    os.makedirs(d, exist_ok=True)
    shutil.copy2('%s/bin/kernel_%s' % (WORK, key), d + '/GstarRecorder.exe')
    shutil.copy2('%s/bin/launcher_%s' % (WORK, key), d + '/Gstar录屏.exe')
    common_files(d, note)
    unpack_runtime('win_x64' if key == 'win_x64' else 'win_i686', d + '/runtime')
    return d


def assemble_mac(dest, kernel, launcher, runtimes, note):
    app = dest + '/Gstar录屏.app'
    macos = app + '/Contents/MacOS'
    res = app + '/Contents/Resources'
    os.makedirs(macos, exist_ok=True)
    os.makedirs(res, exist_ok=True)
    shutil.copy2('%s/bin/%s' % (WORK, launcher), macos + '/Gstar录屏')
    os.chmod(macos + '/Gstar录屏', 0o755)
    shutil.copy2('%s/bin/%s' % (WORK, kernel), res + '/GstarRecorder')
    os.chmod(res + '/GstarRecorder', 0o755)
    shutil.copy2(JAR, res + '/GstarUI.jar')
    shutil.copy2(ICON_PNG, res + '/gstar.png')
    open(app + '/Contents/Info.plist', 'w', encoding='utf-8').write(INFO_PLIST)
    open(res + '/使用说明.txt', 'w', encoding='utf-8').write(note)
    for name, jkey in runtimes.items():
        unpack_runtime(jkey, res + '/' + name)
    return app


def assemble_lin(dest, key, note):
    d = dest + '/Gstar录屏'
    os.makedirs(d, exist_ok=True)
    shutil.copy2('%s/bin/kernel_%s' % (WORK, key), d + '/GstarRecorder')
    shutil.copy2('%s/bin/launcher_%s' % (WORK, key), d + '/Gstar录屏')
    os.chmod(d + '/GstarRecorder', 0o755)
    os.chmod(d + '/Gstar录屏', 0o755)
    common_files(d, note)
    unpack_runtime('linux_x64' if key == 'lin_x64' else 'linux_aarch64', d + '/runtime')
    return d


# ---------------------------------------------------------------- zip
def zip_tree(src_dir, out_path, compress=6):
    with zipfile.ZipFile(out_path, 'w', zipfile.ZIP_DEFLATED,
                         compresslevel=compress, allowZip64=True) as z:
        n = 0
        for dp, ds, fs in os.walk(src_dir):
            for fn in sorted(fs):
                full = os.path.join(dp, fn)
                arc = os.path.relpath(full, os.path.dirname(src_dir))
                st = os.stat(full)
                zi = zipfile.ZipInfo(arc.replace(os.sep, '/'))
                zi.date_time = time.localtime(st.st_mtime)[:6]
                zi.external_attr = (st.st_mode & 0xFFFF) << 16
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.create_system = 3
                with open(full, 'rb') as f:
                    z.writestr(zi, f.read())
                n += 1
    log('  %s  %d 个文件  %.1f MB' %
        (os.path.basename(out_path), n, os.path.getsize(out_path) / 1048576))


def make_dmg(app_dir, out_dmg, volname='Gstar Recorder'):
    """把 .app 做成 macOS DMG 安装盘：镜像内含 App、Applications 快捷方式与说明。

    make_dmg.py 内部用 genisoimage 生成 ISO9660 + Joliet + Rock Ridge 镜像，
    再封装成标准 UDIF(UDZO) DMG；macOS 双击即可挂载、拖拽安装。
    """
    stage = WORK + '/dmg_stage_' + os.path.basename(out_dmg).replace('.dmg', '')
    shutil.rmtree(stage, ignore_errors=True)
    os.makedirs(stage)
    shutil.copytree(app_dir, stage + '/' + os.path.basename(app_dir), symlinks=True)
    os.symlink('/Applications', stage + '/Applications')
    note = app_dir + '/Contents/Resources/使用说明.txt'
    if os.path.exists(note):
        shutil.copy2(note, stage + '/使用说明.txt')
    subprocess.run(['python3.11', DMG, stage, out_dmg, volname], check=True)
    shutil.rmtree(stage, ignore_errors=True)
    log('  %s  %.1f MB' %
        (os.path.basename(out_dmg), os.path.getsize(out_dmg) / 1048576))


# ---------------------------------------------------------------- NSIS
NSIS_INSTALL = r'''Unicode true
!include "MUI2.nsh"
!include "x64.nsh"
!define MUI_ICON "ICON_ICO_PLACEHOLDER"
!define MUI_UNICON "ICON_ICO_PLACEHOLDER"
!define MUI_FINISHPAGE_RUN "$INSTDIR\Gstar录屏.exe"
!define MUI_FINISHPAGE_RUN_TEXT "立即打开 Gstar录屏"

Name "Gstar录屏 2.1.0 · ARCH_LABEL_PLACEHOLDER"
OutFile "OUT_PLACEHOLDER"
InstallDir "$LOCALAPPDATA\Gstar录屏"
InstallDirRegKey HKCU "Software\GstarRecorder" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma
ShowInstDetails nevershow
ShowUninstDetails nevershow
BrandingText "Gstar录屏 2.1.0 · 原生窗口 · 支持 Win7 / 8 / 10 / 11"

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"

Section "主程序" SEC_MAIN
  SectionIn RO
  SetOutPath "$INSTDIR"
  File /r "SRCDIR_PLACEHOLDER\*"
  CreateDirectory "$SMPROGRAMS\Gstar录屏"
  CreateShortCut "$SMPROGRAMS\Gstar录屏\Gstar录屏.lnk" "$INSTDIR\Gstar录屏.exe" "" "$INSTDIR\gstar.png" 0
  CreateShortCut "$SMPROGRAMS\Gstar录屏\使用说明.lnk" "$INSTDIR\使用说明.txt"
  CreateShortCut "$SMPROGRAMS\Gstar录屏\卸载 Gstar录屏.lnk" "$INSTDIR\Uninstall.exe"
  CreateShortCut "$DESKTOP\Gstar录屏.lnk" "$INSTDIR\Gstar录屏.exe" "" "$INSTDIR\gstar.png" 0
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  ${If} ${RunningX64}
    SetRegView 64
  ${EndIf}
  WriteRegStr HKCU "Software\GstarRecorder" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "Software\GstarRecorder" "Arch" "ARCH_LABEL_PLACEHOLDER"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "DisplayName" "Gstar录屏 2.1.0 (ARCH_LABEL_PLACEHOLDER)"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "DisplayVersion" "2.1.0"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "Publisher" "Gstar"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "DisplayIcon" "$INSTDIR\gstar.png"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "UninstallString" "$INSTDIR\Uninstall.exe"
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "NoModify" 1
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder" "NoRepair" 1
SectionEnd

Section "Uninstall"
  ${If} ${RunningX64}
    SetRegView 64
  ${EndIf}
  Delete "$INSTDIR\Gstar录屏.exe"
  Delete "$INSTDIR\GstarRecorder.exe"
  Delete "$INSTDIR\GstarUI.jar"
  Delete "$INSTDIR\gstar.png"
  Delete "$INSTDIR\使用说明.txt"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir /r "$INSTDIR\runtime"
  Delete "$DESKTOP\Gstar录屏.lnk"
  Delete "$SMPROGRAMS\Gstar录屏\Gstar录屏.lnk"
  Delete "$SMPROGRAMS\Gstar录屏\使用说明.lnk"
  Delete "$SMPROGRAMS\Gstar录屏\卸载 Gstar录屏.lnk"
  RMDir "$SMPROGRAMS\Gstar录屏"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\GstarRecorder"
  DeleteRegKey HKCU "Software\GstarRecorder"
SectionEnd
'''

NSIS_SINGLE = r'''Unicode true
SilentInstall silent
OutFile "OUT_PLACEHOLDER"
InstallDir "$LOCALAPPDATA\Gstar录屏"
RequestExecutionLevel user
SetCompressor /SOLID lzma
BrandingText "Gstar录屏 2.1.0 · 单文件绿色版 · 原生窗口"

Section
  ; 版本标记：已释放过则秒开；旧版本目录没有该标记，会被新 exe 覆盖升级
  IfFileExists "$INSTDIR\.gstar_210_native" 0 doInstall
    Exec '"$INSTDIR\Gstar录屏.exe"'
    Goto done
  doInstall:
    SetOutPath "$INSTDIR"
    File /r "SRCDIR_PLACEHOLDER\*"
    FileOpen $0 "$INSTDIR\.gstar_210_native" w
    FileClose $0
    Exec '"$INSTDIR\Gstar录屏.exe"'
  done:
SectionEnd
'''


def build_nsis(src_dir, out_path, arch_label, single=False):
    # NSIS 在 Linux 上对含中文的源目录处理不稳，先复制到纯 ASCII 临时目录
    ascii_src = '/tmp/nsis_src_%s_%s' % (arch_label, 'single' if single else 'install')
    shutil.rmtree(ascii_src, ignore_errors=True)
    shutil.copytree(src_dir, ascii_src, symlinks=True)
    tpl = NSIS_SINGLE if single else NSIS_INSTALL
    txt = (tpl.replace('OUT_PLACEHOLDER', out_path)
              .replace('SRCDIR_PLACEHOLDER', ascii_src)
              .replace('ARCH_LABEL_PLACEHOLDER', arch_label)
              .replace('ICON_ICO_PLACEHOLDER', ICON_ICO))
    p = '/tmp/gstar_%s.nsi' % ('single' if single else 'install')
    open(p, 'w', encoding='utf-8-sig').write(txt)
    subprocess.run(['makensis', p], check=True, stdout=subprocess.DEVNULL)
    log('  %s  %.1f MB' % (os.path.basename(out_path), os.path.getsize(out_path) / 1048576))


# ---------------------------------------------------------------- 主流程
PLATFORM_SPECS = [
    # Windows 只交付免安装单 exe（不生成目录 zip）
    ('win_x64', None, 'win', {}, 'Windows x64'),
    ('win_x86', None, 'win', {}, 'Windows x86'),
    ('mac_x64', 'Gstar录屏_macOS_Intel.dmg', 'mac',
     {'runtimes': {'runtime': 'macosx_x64'}, 'kernel': 'kernel_mac_x64', 'launcher': 'launcher_mac_x64'}, 'macOS Intel'),
    ('mac_arm', 'Gstar录屏_macOS_M系列.dmg', 'mac',
     {'runtimes': {'runtime': 'macosx_aarch64'}, 'kernel': 'kernel_mac_arm', 'launcher': 'launcher_mac_arm'}, 'macOS M系列'),
    ('mac_uni', 'Gstar录屏_macOS_通用版.dmg', 'mac',
     {'runtimes': {'runtime_amd64': 'macosx_x64', 'runtime_arm64': 'macosx_aarch64'},
      'kernel': 'kernel_mac_uni', 'launcher': 'launcher_mac_uni'}, 'macOS 通用版'),
    ('lin_x64', 'Gstar录屏_Linux_x64.zip', 'lin', {}, 'Linux x64'),
    ('lin_arm', 'Gstar录屏_Linux_arm64.zip', 'lin', {}, 'Linux arm64'),
]

COLLECT_README = """Gstar 录屏 v2.1.0 · 全平台合集（原生窗口版）
========================================================
【本次更新】所有桌面版本改为原生图形界面，双击即出现应用窗口，
不再跳转浏览器；Windows 版也不再弹控制台黑框。
macOS 改为 .dmg 安装盘；Windows 精简为只提供免安装单 exe；
Linux 新增 deb / rpm 系统安装包与跨发行版自解压 .run。
窗口内直接完成五平台录制、实时状态、主播历史与文件管理。

【一、选哪个】
  安卓手机/平板          → 安卓/Gstar录屏_v2.1.0_通用版.apk（推荐）
  安卓 arm64 / x86       → 安卓/ 下对应架构包
  Windows 64 位 Win7~11  → Windows/ 下 _x64_ 单文件 exe
  Windows 32 位          → Windows/ 下 _x86_ 单文件 exe
  Intel Mac              → macOS/Gstar录屏_macOS_Intel.dmg
  M 系列 Mac             → macOS/Gstar录屏_macOS_M系列.dmg
  不确定 / 两种 Mac 都要 → macOS/Gstar录屏_macOS_通用版.dmg
  Linux x86_64           → Linux/Gstar录屏_Linux_x64.deb（或 .rpm / .zip）
  Linux ARM64            → Linux/Gstar录屏_Linux_arm64.deb（或 .rpm / .zip）
  所有 Linux 发行版通用   → Linux/Gstar录屏_Linux_通用自解压安装版.run

【二、各平台安装方式】
  Windows：只有一个 exe，双击即用。首次运行自动把内置运行时释放到
           %LOCALAPPDATA%\\Gstar录屏，之后秒开；不写注册表、不弹 UAC、
           不需要管理员权限。整个目录可随时删除，卸载干净。
  macOS：  双击 .dmg 挂载出安装盘，把「Gstar录屏」拖进 Applications 即可；
           也可以不安装，直接在安装盘里双击打开。
           首次打开若被 Gatekeeper 拦截，右键 →「打开」，或执行
           xattr -dr com.apple.quarantine "/Applications/Gstar录屏.app"
  Linux：  四种方式任选其一 ——
           .deb   sudo apt install ./Gstar录屏_Linux_x64.deb
                  （Debian / Ubuntu / 深度 / UOS / 麒麟；卸载 apt remove gstar-recorder）
           .rpm   sudo rpm -i Gstar录屏_Linux_x64.rpm
                  （Fedora / RHEL / Rocky / openEuler 等；卸载 rpm -e gstar-recorder）
           .run   chmod +x 后直接运行，一个文件同时含 x86_64 与 ARM64，
                  免 root、跨发行版、不依赖 FUSE，自动创建应用菜单项；
                  ./xxx.run --gstar-uninstall 可卸载
           .zip   解压后运行 ./Gstar录屏，纯绿色免安装
           deb / rpm 会创建「Gstar录屏」菜单项，程序装在 /opt/gstar-recorder，
           配置与日志写到 ~/.local/share/gstar-recorder，普通用户可正常录制。

【三、内置运行时】
  桌面版自带 Zulu JRE 8（runtime/ 目录），无需安装 Java、无需联网下载依赖，
  也无需 Termux / FFmpeg / 任何第三方运行库。这也是每个平台包约 40 MB 的原因。
  Windows 全部由 Go 1.20.14 静态编译，支持 Win7 / 8 / 8.1 / 10 / 11。
  macOS 首次打开若被拦截：右键「打开」或 xattr -dr com.apple.quarantine
  Linux 需要 X11 图形桌面；.zip 版若无执行权限：chmod +x Gstar录屏 GstarRecorder
  Linux 安装包（deb / rpm / .run）会自动创建应用菜单项，无需手动 chmod。

【四、五平台录制】
  B站 / 快手 / 虎牙：填房间号或直播间链接，自动取最高画质线路。
                     B站原画 / 蓝光需扫码或填 Cookie 登录态。
  抖音 / 斗鱼：平台强制浏览器签名（a_bogus），请在「流地址」粘贴
               浏览器 F12 → Network 复制的 .flv / .m3u8 地址，
               拿到的仍是主播推流的原始最高码率。

【五、功能】
  录制完成自动转 MP4（无损重封装，不重编码，画质与原流一致）；
  自定义保存目录；录制过的主播列表点击再录；断流自动重连；
  实时时长 / 大小 / 码率 / 画质 / 状态；支付宝蓝液态玻璃界面；
  横屏双栏电脑模式 / 竖屏单栏手机模式（安卓）；
  通知栏与文件标题优先显示 UP 主名字。
  桌面窗口通过 127.0.0.1 与本机录制内核通信，不对外暴露服务。

【六、注意】
  · 仅 H.264 + AAC 流自动转 MP4；H.265 / fMP4 会保留原始文件。
  · 所有请求只发往对应平台官方接口与 CDN，不经过任何第三方服务器。
  · 安卓 3 个 APK 与历史版本签名一致，可直接覆盖升级。

【七、目录】
  安卓/     3 个 APK（通用版 / arm64 / x86）
  Windows/  2 个免安装单 exe + 使用说明.txt
  macOS/    3 个 .dmg 安装盘 + 使用说明.txt
  Linux/    2 个 .deb + 2 个 .rpm + 1 个通用 .run + 2 个免安装 zip + 使用说明.txt
  历史版本/ 旧版 APK（仅供回退）
"""


def main():
    if '--no-compile' not in sys.argv:
        compile_all()
    else:
        log('跳过编译，复用 %s/bin 与 %s' % (WORK, JAR))
    os.makedirs(OUT, exist_ok=True)
    # 清掉上一次的平台包，避免残留旧格式
    for pat in ('*.zip', '*.dmg', '*.deb', '*.rpm', '*.run'):
        for f in glob.glob(OUT + '/' + pat):
            os.remove(f)

    packdirs = {}
    log('组装桌面程序（macOS→DMG，Windows→单 exe，Linux→zip）')
    for key, outname, kind, extra, label in PLATFORM_SPECS:
        dest = WORK + '/pack_' + key
        shutil.rmtree(dest, ignore_errors=True)
        os.makedirs(dest)
        if kind == 'win':
            src = assemble_win(dest, key, WIN_NOTE)
        elif kind == 'mac':
            src = assemble_mac(dest, extra['kernel'], extra['launcher'],
                               extra['runtimes'], MAC_NOTE)
        else:
            src = assemble_lin(dest, key, LIN_NOTE)
        log('  %s 组装完成' % label)
        packdirs[key] = dest
        if kind == 'mac':
            make_dmg(src, OUT + '/' + outname)
        elif kind == 'lin':
            zip_tree(src, OUT + '/' + outname)

    log('生成 Windows 免安装单 exe（x64 / x86）')
    build_nsis(packdirs['win_x64'] + '/Gstar录屏',
               TOP + '/Gstar录屏_单文件版_Windows_x64_Win7.exe', 'x64', True)
    build_nsis(packdirs['win_x86'] + '/Gstar录屏',
               TOP + '/Gstar录屏_单文件版_Windows_x86_Win7.exe', 'x86', True)

    linux_pkg.build_all(packdirs['lin_x64'] + '/Gstar录屏',
                        packdirs['lin_arm'] + '/Gstar录屏')

    log('组装全平台合集')
    coll = WORK + '/collection/Gstar录屏_v2.1.0_全平台合集'
    shutil.rmtree(WORK + '/collection', ignore_errors=True)
    os.makedirs(coll)
    open(coll + '/使用说明.txt', 'w', encoding='utf-8-sig').write(COLLECT_README)
    for sub in ('安卓', 'Windows', 'macOS', 'Linux', '历史版本'):
        os.makedirs(coll + '/' + sub, exist_ok=True)
    for f in glob.glob(TOP + '/Gstar录屏_v2.1.0_*.apk'):
        shutil.copy2(f, coll + '/安卓/' + os.path.basename(f))
    for f in glob.glob(TOP + '/Gstar录屏_v1.*.apk'):
        shutil.copy2(f, coll + '/历史版本/' + os.path.basename(f))
    open(coll + '/历史版本/说明.txt', 'w', encoding='utf-8-sig').write(
        '历史版本（仅供回退，日常请用 安卓/ 里的 v2.1.0）\n')
    # Windows：只要单文件 exe
    for f in sorted(glob.glob(TOP + '/Gstar录屏_单文件版_*.exe')):
        shutil.copy2(f, coll + '/Windows/' + os.path.basename(f))
    open(coll + '/Windows/使用说明.txt', 'w', encoding='utf-8-sig').write(WIN_NOTE)
    # macOS：直接放 dmg 安装盘，不再展开 .app（避免体积翻倍）
    for f in sorted(glob.glob(OUT + '/*.dmg')):
        shutil.copy2(f, coll + '/macOS/' + os.path.basename(f))
    open(coll + '/macOS/使用说明.txt', 'w', encoding='utf-8').write(MAC_NOTE)
    # Linux：安装包 + 免安装 zip + 说明（不再展开目录，避免体积翻倍）
    lin_pkgs = (sorted(glob.glob(OUT + '/*.deb')) +
                sorted(glob.glob(OUT + '/*.rpm')) +
                sorted(glob.glob(OUT + '/*.run')) +
                sorted(glob.glob(OUT + '/Gstar录屏_Linux_*.zip')))
    for f in lin_pkgs:
        shutil.copy2(f, coll + '/Linux/' + os.path.basename(f))
    open(coll + '/Linux/使用说明.txt', 'w', encoding='utf-8').write(LIN_NOTE)
    zip_tree(coll, TOP + '/Gstar录屏_v2.1.0_全平台合集.zip', compress=6)

    log('=== 全部完成 ===')
    for f in sorted(glob.glob(OUT + '/*.dmg') + glob.glob(OUT + '/*.zip') +
                    glob.glob(OUT + '/*.deb') + glob.glob(OUT + '/*.rpm') +
                    glob.glob(OUT + '/*.run')):
        print('  %-46s %6.1f MB' % (os.path.basename(f), os.path.getsize(f) / 1048576))
    for f in sorted(glob.glob(TOP + '/*.exe')):
        print('  %-46s %6.1f MB' % (os.path.basename(f), os.path.getsize(f) / 1048576))
    print('  %-46s %6.1f MB' % ('全平台合集.zip',
          os.path.getsize(TOP + '/Gstar录屏_v2.1.0_全平台合集.zip') / 1048576))


if __name__ == '__main__':
    main()
