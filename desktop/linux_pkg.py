#!/usr/bin/env python3.11
"""Gstar录屏 Linux 安装包生成：deb / rpm / 自解压 .run（双架构自适应）。

deb / rpm 把程序装到只读的 /opt/gstar-recorder，启动脚本用 GSTAR_DATA
把配置、端口文件和日志写到用户目录；同时注册 .desktop 菜单项与图标。
.run 为纯 POSIX sh 自解压单文件，装到 ~/.local/share/gstar-recorder，
不需要 root、不依赖 FUSE，内置 x86_64 + aarch64 两套运行时按 uname -m 选择。
"""
import glob
import os
import shutil
import subprocess
import time

TOP = '/workspace'
OUT = TOP + '/Gstar录屏_桌面版'
WORK = '/tmp/gstar_build'
ICON_PNG = TOP + '/GstarRecorder/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png'

VERSION = '2.1.0'
PKG = 'gstar-recorder'
INSTALL_ROOT = '/opt/gstar-recorder'


def log(*a):
    print('[%s]' % time.strftime('%H:%M:%S'), *a, flush=True)


# ---------------------------------------------------------------- 系统级安装的启动器 / 菜单项
# 程序装在 /opt（只读），数据目录必须是纯 ASCII，避免 C locale 下 Java getenv 乱码。
WRAPPER = r'''#!/bin/sh
# Gstar录屏 启动器（deb / rpm 安装版）
# 程序目录只读，配置与运行时数据写到用户可写目录。
HOME_DIR="${HOME:-/tmp}"
DATA="${XDG_DATA_HOME:-$HOME_DIR/.local/share}/gstar-recorder"
if ! mkdir -p "$DATA" 2>/dev/null; then
    DATA="$HOME_DIR/.gstar-recorder"
    mkdir -p "$DATA" 2>/dev/null || true
fi
export GSTAR_DATA="$DATA"
exec /opt/gstar-recorder/Gstar录屏/Gstar录屏 "$@"
'''

DESKTOP = r'''[Desktop Entry]
Type=Application
Version=1.0
Name=Gstar录屏
GenericName=直播录制
Comment=多平台直播录制工具（B站 / 抖音 / 快手 / 斗鱼 / 虎牙）
Exec=/usr/bin/gstar-recorder
Icon=/usr/share/icons/hicolor/256x256/apps/gstar-recorder.png
Terminal=false
Categories=AudioVideo;Video;Recorder;
Keywords=live;record;recorder;bilibili;douyin;
StartupNotify=true
'''

LIN_PKG_NOTE = r"""Gstar 录屏 · Linux 安装包  [v2.1.0 · 原生窗口]
========================================================
【重要】桌面版是原生图形界面，双击即出现应用窗口，不跳转浏览器，
        也不需要你安装 Java —— 运行时已内置。

一、选哪个安装包
  1) .deb —— Debian / Ubuntu / Linux Mint / 深度 deepin / UOS / 麒麟 等
       sudo apt install ./Gstar录屏_Linux_x64.deb     （推荐，会自动补依赖）
       或 sudo dpkg -i Gstar录屏_Linux_x64.deb
       卸载：sudo apt remove gstar-recorder
  2) .rpm —— Fedora / RHEL / CentOS / Rocky / AlmaLinux / openSUSE /
             欧拉 openEuler / 龙蜥 Anolis 等
       sudo rpm -i Gstar录屏_Linux_x64.rpm
       或 sudo dnf install ./Gstar录屏_Linux_x64.rpm
       卸载：sudo rpm -e gstar-recorder
  3) .run —— 通用自解压安装版，一个文件同时含 x86_64 与 ARM64，
             跨发行版、不需要 root、不依赖 FUSE。
       chmod +x Gstar录屏_Linux_通用自解压安装版.run
       ./Gstar录屏_Linux_通用自解压安装版.run
       只安装不启动：./xxx.run --gstar-install-only
       卸载：./xxx.run --gstar-uninstall
  4) .zip —— 免安装解压版，解压后运行 ./Gstar录屏 即可。

  x64 用于普通 PC / 服务器（x86_64）；arm64 用于树莓派 4/5、
  ARM 服务器、ARM 云主机（aarch64）。不确定就选 x64。

二、安装后怎么用
  deb / rpm 会创建应用菜单项「Gstar录屏」，从应用列表点开即可；
  也可以终端执行 gstar-recorder。
  程序文件在 /opt/gstar-recorder/（只读），配置、日志、录制记录写在
  ~/.local/share/gstar-recorder/，因此普通用户也能正常录制。
  .run 版则整体装在 ~/.local/share/gstar-recorder/，同样有菜单项。
  窗口内填房间号 → 点「开始录制」；关闭窗口自动停止录制并退出后台内核。

三、要求与说明
  · 需要图形桌面环境（X11，或 Wayland + XWayland）。
  · 内置 Zulu JRE 8 与 Go 静态内核，无需联网下载依赖、无需 FFmpeg。
  · 卸载 deb / rpm 不会删除已录制的视频；.run 卸载只删程序目录，
    录制文件与配置保留在各自目录，可手动清理。

五平台：B站 / 快手 / 虎牙 自动取流；抖音 / 斗鱼 粘贴流地址直录。
录制完成自动转 MP4（无损重封装，不重编码，画质与原流一致）。
仅 H.264 + AAC 流自动转 MP4；H.265 / fMP4 会保留原始文件。
所有请求只发往对应平台官方接口与 CDN，不经过任何第三方服务器。
"""


# ---------------------------------------------------------------- 系统目录树（deb / rpm 共用）
def stage_system(src_dir, root):
    """把 Linux 程序目录组装成 FHS 系统安装树。src_dir 为 .../Gstar录屏/。"""
    shutil.rmtree(root, ignore_errors=True)
    os.makedirs(root)

    app = root + INSTALL_ROOT
    os.makedirs(app)
    shutil.copytree(src_dir, app + '/Gstar录屏', symlinks=True)

    os.makedirs(root + '/usr/bin')
    with open(root + '/usr/bin/gstar-recorder', 'w', encoding='utf-8') as f:
        f.write(WRAPPER)
    os.chmod(root + '/usr/bin/gstar-recorder', 0o755)

    os.makedirs(root + '/usr/share/applications')
    with open(root + '/usr/share/applications/gstar-recorder.desktop', 'w',
              encoding='utf-8') as f:
        f.write(DESKTOP)

    icdir = root + '/usr/share/icons/hicolor/256x256/apps'
    os.makedirs(icdir)
    shutil.copy2(ICON_PNG, icdir + '/gstar-recorder.png')

    doc = root + '/usr/share/doc/' + PKG
    os.makedirs(doc)
    with open(doc + '/使用说明.txt', 'w', encoding='utf-8') as f:
        f.write(LIN_PKG_NOTE)
    return root


# ---------------------------------------------------------------- deb
DEB_CONTROL = r'''Package: PKG_PLACEHOLDER
Version: VERSION_PLACEHOLDER
Section: video
Priority: optional
Architecture: ARCH_PLACEHOLDER
Maintainer: Gstar <gstar@localhost>
Description: Gstar录屏 - 多平台直播录制工具
 原生图形窗口，不跳转浏览器，支持 B站 / 抖音 / 快手 / 斗鱼 / 虎牙。
 录制完成无损转 MP4，内置 Java 运行时与静态录制内核，无需额外依赖。
 安装后从应用菜单「Gstar录屏」启动，或终端执行 gstar-recorder。
'''


def make_deb(src_dir, deb_arch, out_path):
    stage = WORK + '/deb_' + deb_arch
    shutil.rmtree(stage, ignore_errors=True)
    root = stage + '/root'
    stage_system(src_dir, root)
    os.makedirs(root + '/DEBIAN')
    ctl = (DEB_CONTROL.replace('PKG_PLACEHOLDER', PKG)
                      .replace('VERSION_PLACEHOLDER', VERSION)
                      .replace('ARCH_PLACEHOLDER', deb_arch))
    with open(root + '/DEBIAN/control', 'w', encoding='utf-8') as f:
        f.write(ctl)
    os.chmod(root + '/DEBIAN/control', 0o644)
    # --root-owner-group 让所有文件属主为 root:root，无需 fakeroot
    subprocess.run(['dpkg-deb', '--root-owner-group', '--build', root, out_path],
                   check=True, stdout=subprocess.DEVNULL)
    log('  %s  %.1f MB' % (os.path.basename(out_path),
                           os.path.getsize(out_path) / 1048576))


# ---------------------------------------------------------------- rpm
RPM_SPEC = r'''%global debug_package %{nil}
%global __os_install_post %{nil}
%global _build_id_links none
%define _binary_payload w6.xzdio
Name: PKG_PLACEHOLDER
Version: VERSION_PLACEHOLDER
Release: 1
Summary: Gstar录屏 - 多平台直播录制工具
License: Proprietary
BuildArch: ARCH_PLACEHOLDER
AutoReqProv: no
URL: https://localhost/

%description
Gstar录屏 桌面原生窗口版，不跳转浏览器，支持 B站 / 抖音 / 快手 / 斗鱼 / 虎牙。
录制完成无损转 MP4，内置 Java 运行时与静态录制内核，无需额外运行库。
安装后从应用菜单「Gstar录屏」启动，或终端执行 gstar-recorder。

%install
rm -rf %{buildroot}
cp -a STAGE_PLACEHOLDER/. %{buildroot}/

%files
%defattr(-,root,root,-)
/opt/gstar-recorder
/usr/bin/gstar-recorder
/usr/share/applications/gstar-recorder.desktop
/usr/share/icons/hicolor/256x256/apps/gstar-recorder.png
/usr/share/doc/gstar-recorder
'''


RCFILE = WORK + '/gstar_rpmrc'


def ensure_rcfile():
    """rpm 默认只允许 x86_64 主机构建 x86_64/noarch；追加 aarch64 兼容项，
    使本机也能交叉打包 ARM64 的 rpm（纯文件打包，不涉及编译）。"""
    os.makedirs(WORK, exist_ok=True)
    with open(RCFILE, 'w', encoding='utf-8') as f:
        f.write('include: /usr/lib/rpm/rpmrc\n')
        f.write('# 允许在 x86_64 主机上交叉打包 aarch64 的 rpm\n')
        f.write('buildarch_compat: x86_64: aarch64 noarch\n')


def make_rpm(src_dir, rpm_arch, out_path):
    ensure_rcfile()
    stage = WORK + '/rpm_' + rpm_arch
    shutil.rmtree(stage, ignore_errors=True)
    root = stage + '/root'
    stage_system(src_dir, root)
    top = stage + '/top'
    for d in ('BUILD', 'RPMS', 'SOURCES', 'SPECS', 'SRPMS', 'BUILDROOT'):
        os.makedirs(top + '/' + d, exist_ok=True)
    spec = (RPM_SPEC.replace('PKG_PLACEHOLDER', PKG)
                    .replace('VERSION_PLACEHOLDER', VERSION)
                    .replace('ARCH_PLACEHOLDER', rpm_arch)
                    .replace('STAGE_PLACEHOLDER', root))
    sp = top + '/SPECS/gstar.spec'
    with open(sp, 'w', encoding='utf-8') as f:
        f.write(spec)
    r = subprocess.run(['rpmbuild', '-bb', '--rcfile', RCFILE,
                        '--target', rpm_arch,
                        '--define', '_topdir ' + top,
                        '--define', '_builddir ' + top + '/BUILD', sp],
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                       text=True)
    if r.returncode:
        raise RuntimeError('rpmbuild 失败 (%s):\n%s' % (rpm_arch, r.stdout[-3000:]))
    built = glob.glob(top + '/RPMS/*/*.rpm')
    if not built:
        raise RuntimeError('rpmbuild 未产出 rpm: ' + rpm_arch)
    shutil.copy2(built[0], out_path)
    log('  %s  %.1f MB' % (os.path.basename(out_path),
                           os.path.getsize(out_path) / 1048576))


# ---------------------------------------------------------------- 自解压 .run（双架构）
RUN_HEADER = r'''#!/bin/sh
# Gstar录屏 v2.1.0 · Linux 通用自解压安装版（x86_64 + aarch64 自适应）
# 纯 POSIX sh，不需要 root / FUSE / 任何外部打包工具。
set -e

MARK=".gstar_210_native"
APP_DIR="${GSTAR_INSTALL_DIR:-${HOME:-/tmp}/.local/share/gstar-recorder}"
DESKTOP_DIR="${XDG_DATA_HOME:-${HOME:-/tmp}/.local/share}/applications"

if [ "${1:-}" = "--gstar-uninstall" ]; then
    rm -rf "$APP_DIR"
    rm -f "$DESKTOP_DIR/gstar-recorder.desktop"
    echo "Gstar录屏 已卸载：$APP_DIR"
    echo "（已录制的视频与配置未删除，如需清理请手动删除上述目录）"
    exit 0
fi

case "$(uname -m)" in
    x86_64|amd64)   ARCH=x64 ;;
    aarch64|arm64|armv8*|armv7*) ARCH=arm64 ;;
    *) echo "Gstar录屏：不支持的 CPU 架构 $(uname -m)（仅支持 x86_64 / aarch64）" >&2
       exit 1 ;;
esac

if [ ! -f "$APP_DIR/$MARK" ] || [ "${1:-}" = "--gstar-reinstall" ]; then
    echo "Gstar录屏：正在安装到 $APP_DIR （架构 $ARCH）…"
    mkdir -p "$APP_DIR"
    rm -rf "$APP_DIR/x64" "$APP_DIR/arm64"
    # + 号后的 10 位数字是 payload 起始字节（1-based），由打包脚本填入；
    # 直接写死数值，避免 dash 把补零数字当八进制、也无需任何外部命令。
    tail -c +0000000000 "$0" | tar xzf - -C "$APP_DIR" \
        "$ARCH" "gstar.png" "使用说明.txt"
    # 版本标记（升级后首次运行会重新释放）
    printf '2.1.0\n' > "$APP_DIR/$MARK"
    printf '#!/bin/sh\nexec "%s/%s/Gstar录屏/Gstar录屏" "$@"\n' \
        "$APP_DIR" "$ARCH" > "$APP_DIR/gstar-recorder"
    chmod 755 "$APP_DIR/gstar-recorder"
    # 应用菜单项（路径写绝对路径，desktop 不支持 ~）
    mkdir -p "$DESKTOP_DIR"
    {
        printf '[Desktop Entry]\nType=Application\nVersion=1.0\n'
        printf 'Name=Gstar录屏\nGenericName=直播录制\n'
        printf 'Comment=多平台直播录制工具（B站 / 抖音 / 快手 / 斗鱼 / 虎牙）\n'
        printf 'Exec="%s"\n' "$APP_DIR/gstar-recorder"
        printf 'Icon="%s"\n' "$APP_DIR/gstar.png"
        printf 'Terminal=false\nCategories=AudioVideo;Video;Recorder;\n'
        printf 'StartupNotify=true\n'
    } > "$DESKTOP_DIR/gstar-recorder.desktop"
    echo "Gstar录屏：安装完成。应用菜单里已出现「Gstar录屏」。"
    if [ "${1:-}" = "--gstar-install-only" ]; then exit 0; fi
fi

if [ "${1:-}" = "--gstar-install-only" ]; then exit 0; fi
exec "$APP_DIR/gstar-recorder" "$@"
'''


def make_run(src_x64, src_arm, out_path):
    stage = WORK + '/run_stage'
    shutil.rmtree(stage, ignore_errors=True)
    os.makedirs(stage)
    shutil.copytree(src_x64, stage + '/x64/Gstar录屏', symlinks=True)
    shutil.copytree(src_arm, stage + '/arm64/Gstar录屏', symlinks=True)
    shutil.copy2(ICON_PNG, stage + '/gstar.png')
    with open(stage + '/使用说明.txt', 'w', encoding='utf-8') as f:
        f.write(LIN_PKG_NOTE)

    payload = WORK + '/run_payload.tar.gz'
    if os.path.exists(payload):
        os.remove(payload)
    subprocess.run(['tar', '-I', 'gzip -1', '-cf', payload,
                    '-C', stage, 'x64', 'arm64', 'gstar.png', '使用说明.txt'],
                   check=True)

    # 占位符固定 10 位：填入 payload 起始字节（= header 长度 + 1），
    # 替换后 header 长度不变，偏移才准确。
    off = len(RUN_HEADER.encode('utf-8'))
    header = RUN_HEADER.replace('0000000000', '%010d' % (off + 1))
    assert len(header.encode('utf-8')) == off, 'header 长度漂移'
    with open(out_path, 'wb') as f:
        f.write(header.encode('utf-8'))
        with open(payload, 'rb') as p:
            shutil.copyfileobj(p, f, 1024 * 1024)
    os.chmod(out_path, 0o755)
    log('  %s  %.1f MB  (header %d B, payload 起始字节 %d)' %
        (os.path.basename(out_path), os.path.getsize(out_path) / 1048576,
         off, off + 1))


# ---------------------------------------------------------------- 入口
def build_all(lin_x64_dir, lin_arm_dir):
    """生成 4 个系统安装包 + 1 个自解压单文件。返回产出文件列表。"""
    log('生成 Linux 安装包（deb / rpm / 自解压 run）')
    os.makedirs(OUT, exist_ok=True)
    out = []
    specs = [
        (lin_x64_dir, 'amd64', 'x86_64', 'x64'),
        (lin_arm_dir, 'arm64', 'aarch64', 'arm64'),
    ]
    for src, deb_a, rpm_a, tag in specs:
        for ext, fn, arch in (('deb', make_deb, deb_a), ('rpm', make_rpm, rpm_a)):
            p = '%s/Gstar录屏_Linux_%s.%s' % (OUT, tag, ext)
            fn(src, arch, p)
            out.append(p)
    p = OUT + '/Gstar录屏_Linux_通用自解压安装版.run'
    make_run(lin_x64_dir, lin_arm_dir, p)
    out.append(p)
    return out
