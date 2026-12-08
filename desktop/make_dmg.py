#!/usr/bin/env python3.11
"""在 Linux 上生成标准 UDIF (UDZO / zlib) DMG 磁盘镜像。

思路：
  1) genisoimage 生成 ISO9660 + Joliet(Unicode 中文名) + Rock Ridge(权限/符号链接/深目录) 镜像；
  2) 按 UDIF 规范把镜像按 1 MiB 分块做 zlib 压缩，生成 BLKX(mish) 块表；
  3) 写 resource-fork XML plist 与 512 字节 koly trailer。

这样产出的 .dmg 与 `hdiutil convert -format UDZO` 从 ISO 转换出的格式一致，
macOS 双击即可挂载。用 dmg2img 可在本机完整回解校验。
"""
import base64
import os
import struct
import subprocess
import sys
import uuid
import zlib

CHUNK = 1024 * 1024                 # 1 MiB = 2048 个 512 字节扇区
TYPE_RAW = 0x00000001              # 未压缩
TYPE_ZLIB = 0x80000005             # zlib 压缩
TYPE_TERM = 0xFFFFFFFF             # 结束


def log(*a):
    print('[dmg]', *a, flush=True)


def make_iso(src_dir, iso_path, volname):
    """把目录做成 ISO9660 + Joliet + Rock Ridge 镜像。
    -J      Joliet: UCS-2 中文长文件名
    -R      Rock Ridge: 保留 Unix 权限、符号链接、长名
    -D      不做深目录重定位，保证 8 层以上的目录树在 Joliet/RR 里都完整
    """
    cmd = ['genisoimage', '-quiet', '-o', iso_path,
           '-J', '-joliet-long', '-R', '-D',
           '-allow-multidot', '-relaxed-filenames',
           '-V', volname, '-input-charset', 'utf-8',
           '-uid', '0', '-gid', '0', src_dir]
    subprocess.run(cmd, check=True)
    return iso_path


def blkx_table(sector_count, runs, data_len):
    """返回 BLKX(mish) 表的 base64 编码字节。"""
    h = bytearray(204)
    struct.pack_into('>4sI', h, 0, b'mish', 1)
    struct.pack_into('>Q', h, 8, 0)                       # 起始扇区
    struct.pack_into('>Q', h, 16, sector_count)           # 总扇区数
    struct.pack_into('>Q', h, 24, 0)                      # 数据起始
    struct.pack_into('>I', h, 32, CHUNK // 512)           # 解压缓冲（扇区）
    struct.pack_into('>I', h, 36, 0)                      # blocksDescriptor
    struct.pack_into('>I', h, 64, 0)                      # checksumType = none
    struct.pack_into('>I', h, 68, 0)                      # checksumSize
    struct.pack_into('>I', h, 200, len(runs) + 1)         # runs 数（含结束块）
    out = bytearray(h)
    for typ, sec_start, sec_count, comp_off, comp_len in runs:
        out += struct.pack('>IIQQQQ', typ, 0, sec_start, sec_count, comp_off, comp_len)
    out += struct.pack('>IIQQQQ', TYPE_TERM, 0, 0, sector_count, data_len, 0)
    return bytes(out)


def plist_xml(blkx_bytes):
    b64 = base64.b64encode(blkx_bytes).decode('ascii')
    # 每 76 字符换行，符合 Apple plist 习惯
    b64 = '\n'.join(b64[i:i + 76] for i in range(0, len(b64), 76))
    return ('''<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>resource-fork</key>
  <dict>
    <key>blkx</key>
    <array>
      <dict>
        <key>Attributes</key><string>0x0050</string>
        <key>CFName</key><string>whole disk</string>
        <key>Data</key>
        <data>
%s
        </data>
        <key>ID</key><string>0</string>
        <key>Name</key><string>whole disk</string>
      </dict>
    </array>
  </dict>
</dict>
</plist>
''' % b64).encode('utf-8')


def koly_trailer(data_len, xml_offset, xml_len, sector_count):
    k = bytearray(512)
    struct.pack_into('>4s', k, 0, b'koly')
    struct.pack_into('>I', k, 4, 4)                  # version
    struct.pack_into('>I', k, 8, 512)                # headerSize
    struct.pack_into('>I', k, 12, 1)                 # flags
    struct.pack_into('>Q', k, 16, 0)                 # runningDataForkOffset
    struct.pack_into('>Q', k, 24, 0)                 # dataForkOffset
    struct.pack_into('>Q', k, 32, data_len)          # dataForkLength
    struct.pack_into('>Q', k, 40, 0)                 # rsrcForkOffset
    struct.pack_into('>Q', k, 48, 0)                 # rsrcForkLength
    struct.pack_into('>I', k, 56, 1)                 # segmentNumber
    struct.pack_into('>I', k, 60, 1)                 # segmentCount
    k[64:80] = uuid.uuid4().bytes                   # segmentID
    struct.pack_into('>I', k, 80, 0)                 # dataChecksumType = none
    struct.pack_into('>I', k, 84, 0)                 # dataChecksumSize
    struct.pack_into('>Q', k, 216, xml_offset)       # XMLOffset
    struct.pack_into('>Q', k, 224, xml_len)          # XMLLength
    struct.pack_into('>I', k, 352, 2)                # header checksumType = CRC32
    struct.pack_into('>I', k, 356, 32)               # checksumSize
    crc = zlib.crc32(bytes(k[:352])) & 0xffffffff
    struct.pack_into('>I', k, 360, crc)
    struct.pack_into('>I', k, 488, 1)                # imageVariant
    struct.pack_into('>Q', k, 492, sector_count)     # sectorCount
    return bytes(k)


def build_dmg(iso_path, dmg_path):
    with open(iso_path, 'rb') as f:
        raw = f.read()
    if len(raw) % 512:
        raw += b'\0' * (512 - len(raw) % 512)
    sector_count = len(raw) // 512

    comp = bytearray()
    runs = []
    for off in range(0, len(raw), CHUNK):
        block = raw[off:off + CHUNK]
        z = zlib.compress(block, 9)
        sec_start, sec_count = off // 512, len(block) // 512
        if len(z) < len(block):
            runs.append((TYPE_ZLIB, sec_start, sec_count, len(comp), len(z)))
            comp += z
        else:
            runs.append((TYPE_RAW, sec_start, sec_count, len(comp), len(block)))
            comp += block
    data_len = len(comp)

    xml = plist_xml(blkx_table(sector_count, runs, data_len))
    koly = koly_trailer(data_len, data_len, len(xml), sector_count)

    with open(dmg_path, 'wb') as f:
        f.write(comp)
        f.write(xml)
        f.write(koly)
    log('%s  %.1f MB (原始 %.1f MB, %d 块, %d 扇区)' %
        (os.path.basename(dmg_path), os.path.getsize(dmg_path) / 1048576,
         len(raw) / 1048576, len(runs), sector_count))
    return dmg_path


def main():
    if len(sys.argv) < 4:
        print('用法: make_dmg.py <源目录> <输出.dmg> <卷标>')
        sys.exit(1)
    src, out, vol = sys.argv[1], sys.argv[2], sys.argv[3]
    iso = out[:-4] + '.iso'
    make_iso(src, iso, vol)
    build_dmg(iso, out)
    os.remove(iso)


if __name__ == '__main__':
    main()
