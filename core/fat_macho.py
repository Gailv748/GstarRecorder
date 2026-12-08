#!/usr/bin/env python3.11
"""把两个 thin Mach-O (x86_64 / arm64) 合成 macOS universal fat binary。

fat_header: magic 0xCAFEBABE (大端), nfat_arch
fat_arch  : cputype, cpusubtype, offset, size, align —— 均为大端 u32
无需 macOS 工具链，纯字节拼接即可被 macOS 识别执行。
"""
import struct
import sys

CPU_X86_64 = 0x01000007
CPU_ARM64 = 0x0100000C
SUB_X86_64_ALL = 3
SUB_ARM64_ALL = 0
ALIGN = 12  # 2^12 = 4096 字节对齐


def check_macho(data, name):
    magic = data[:4]
    if magic not in (b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe", b"\xfe\xed\xfa\xcf"):
        raise SystemExit(f"{name} 不是 64 位 Mach-O: {magic.hex()}")
    cputype = struct.unpack_from("<I", data, 4)[0]
    return cputype


def main():
    intel_path, apple_path, out_path = sys.argv[1:4]
    a = open(intel_path, "rb").read()
    b = open(apple_path, "rb").read()
    ca, cb = check_macho(a, intel_path), check_macho(b, apple_path)
    print(f"intel cpu=0x{ca:08x} size={len(a)}  apple cpu=0x{cb:08x} size={len(b)}")
    if ca != CPU_X86_64 or cb != CPU_ARM64:
        raise SystemExit("Mach-O CPU 类型不符合预期")

    header_size = 8 + 2 * 20
    mask = (1 << ALIGN) - 1

    def align(v):
        return (v + mask) & ~mask

    off_a = align(header_size)
    off_b = align(off_a + len(a))
    total = off_b + len(b)

    fat = bytearray(total)
    struct.pack_into(">II", fat, 0, 0xCAFEBABE, 2)
    struct.pack_into(">IIIII", fat, 8,
                     CPU_X86_64, SUB_X86_64_ALL, off_a, len(a), ALIGN)
    struct.pack_into(">IIIII", fat, 28,
                     CPU_ARM64, SUB_ARM64_ALL, off_b, len(b), ALIGN)
    fat[off_a:off_a + len(a)] = a
    fat[off_b:off_b + len(b)] = b
    open(out_path, "wb").write(fat)
    print(f"universal 已生成: {out_path} ({total} 字节)")


if __name__ == "__main__":
    main()
