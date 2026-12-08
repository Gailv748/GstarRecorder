import Foundation

/// FLV 解析 + 无损转 MP4。H.264/AAC 不重编码，只做容器转换。
enum FLVRemuxer {

    static func remux(data: Data, out: FileHandle, wallMs: Int64) throws -> Int {
        let writer = MP4Writer()
        try parseFLV(data, writer: writer)
        guard writer.hasVideo else { throw AppError.message("FLV 中没有 H.264 视频流") }
        writer.rescaleToWall(wallMs)
        let mp4 = try writer.build()
        out.write(mp4)
        return mp4.count
    }

    // MARK: - FLV 解析

    private static func parseFLV(_ d: Data, writer: MP4Writer) throws {
        guard d.count >= 9, String(decoding: d.prefix(3), as: UTF8.self) == "FLV" else {
            throw AppError.message("不是有效的 FLV 文件")
        }
        var pos = 9
        // PreviousTagSize0
        if pos + 4 <= d.count { pos += 4 }

        var videoTS = Int64(-1)
        var audioTS = Int64(-1)

        while pos + 11 <= d.count {
            let tagType = d[pos]
            let dataSize = Int(readU24(d, pos + 1))
            let ts = Int64(readU24(d, pos + 4)) | (Int64(d[pos + 7]) << 24)
            pos += 11
            guard pos + dataSize <= d.count, dataSize > 0 else { break }
            let payload = d.subdata(in: pos..<(pos + dataSize))
            pos += dataSize
            if pos + 4 <= d.count { pos += 4 }   // PreviousTagSizeN

            switch tagType {
            case 9:   // video
                parseVideo(payload, ts: ts, writer: writer, lastTS: &videoTS)
            case 8:   // audio
                parseAudio(payload, ts: ts, writer: writer, lastTS: &audioTS)
            default:
                break
            }
        }
    }

    private static func parseVideo(_ p: Data, ts: Int64, writer: MP4Writer, lastTS: inout Int64) {
        guard !p.isEmpty else { return }
        let first = p[p.startIndex]
        let frameType = Int(first >> 4)          // 1=key, 2=inter
        let codec = Int(first & 0x0F)
        guard codec == 7 else { return }         // AVC
        guard p.count >= 5 else { return }

        let avcPacketType = p[p.startIndex + 1]
        let cts = Int64(readU24(p, 2))           // composition time offset
        let nalu = p.subdata(in: (p.startIndex + 5)..<p.endIndex)

        if avcPacketType == 0 {
            // AVCDecoderConfigurationRecord
            configureAVC(nalu, writer: writer)
            return
        }

        var t = ts
        if lastTS >= 0 && (t <= lastTS || t - lastTS > 3000) { t = lastTS + 40 }
        lastTS = t

        // NALU 长度前缀转换：FLV 里是 4 字节长度，MP4 AVCC 也是 4 字节长度，直接可用
        writer.addVideo(Mp4Sample(isVideo: true, data: nalu, dtsMs: t,
                                   ctsMs: cts, keyframe: frameType == 1))
    }

    private static func configureAVC(_ cfg: Data, writer: MP4Writer) {
        // cfg = AVCDecoderConfigurationRecord:
        // [0]=1, [1]=profile, [2]=compat, [3]=level,
        // [4]=0xFC|lengthSizeMinusOne, [5..]=numSPS + SPS... + numPPS + PPS...
        guard cfg.count >= 7 else { return }
        let lengthSize = Int(cfg[cfg.startIndex + 4] & 0x03) + 1
        guard lengthSize == 4 else { return }   // 仅支持 4 字节长度前缀（主流）

        var width = 0, height = 0
        // 从第一个 SPS 解析分辨率
        let numSPS = Int(cfg[cfg.startIndex + 5] & 0x1F)
        var idx = 6
        if numSPS > 0, idx + 2 <= cfg.count {
            let spsLen = Int(readU16(cfg, idx)); idx += 2
            if idx + spsLen <= cfg.count {
                let sps = cfg.subdata(in: idx..<(idx + spsLen))
                (width, height) = parseSPSResolution(sps)
            }
        }
        writer.setVideoConfig(cfg, width: width, height: height)
    }

    private static func parseAudio(_ p: Data, ts: Int64, writer: MP4Writer, lastTS: inout Int64) {
        guard !p.isEmpty else { return }
        let first = p[p.startIndex]
        let format = Int(first >> 4)
        guard format == 10 else { return }       // AAC
        let rateBits = Int((first >> 2) & 0x03)
        let rates = [96000, 88200, 64000, 48000]
        let rate = rates[rateBits < rates.count ? rateBits : 3]
        guard p.count >= 2 else { return }

        let aacType = p[p.startIndex + 1]
        let payload = p.subdata(in: (p.startIndex + 2)..<p.endIndex)

        if aacType == 0 {
            // AudioSpecificConfig
            let asc = parseASC(payload)
            writer.setAudioConfig(asc, rate: rate, channels: 2)
            return
        }

        var t = ts
        if lastTS >= 0 && (t <= lastTS || t - lastTS > 3000) { t = lastTS + 21 }
        lastTS = t
        writer.addAudio(Mp4Sample(isVideo: false, data: payload, dtsMs: t, ctsMs: 0, keyframe: false))
    }

    /// 从 AAC ADTS 的 AudioSpecificConfig 提取通道数（简化：默认 2，5.1 也能播）
    private static func parseASC(_ asc: Data) -> Data { asc }

    // MARK: - SPS 分辨率解析（简化版 Exp-Golomb）

    private static func parseSPSResolution(_ sps: Data) -> (Int, Int) {
        guard sps.count > 4 else { return (0, 0) }
        // 跳过 NAL header + profile/level，解析 seq_parameter_set_id
        var bits = BitReader(sps.subdata(in: 1..<sps.endIndex))
        _ = bits.readBits(8)   // profile_idc
        _ = bits.readBits(8)   // constraint flags + reserved
        _ = bits.readBits(8)   // level_idc
        guard let spsID = bits.readUE() else { return (0, 0) }
        if spsID > 31 { return (0, 0) }

        var chroma = 1, bitDepthLuma = 8, bitDepthChroma = 8
        if spsID == 100 || spsID == 110 || spsID == 122 || spsID == 244 ||
           spsID == 44 || spsID == 83 || spsID == 86 || spsID == 118 || spsID == 128 {
            guard let c = bits.readUE() else { return (0, 0) }
            chroma = c
            if chroma == 3 { _ = bits.readBits(1) }
            guard let b1 = bits.readUE(), let b2 = bits.readUE() else { return (0, 0) }
            bitDepthLuma = 8 + b1
            bitDepthChroma = 8 + b2
            _ = bits.readBits(1)   // qpprime_y_zero_transform_bypass_flag
            if let seqMatrix = bits.readBit(), seqMatrix == 1 {
                skipScalingList(&bits, count: chroma == 3 ? 12 : 8)
            }
        }
        _ = bits.readUE()   // log2_max_frame_num_minus4
        let picOrder = bits.readUE() ?? 0
        if picOrder == 0 { _ = bits.readUE() }
        else if picOrder == 1 {
            _ = bits.readBit()
            _ = bits.readUE(); _ = bits.readUE()
            let n = bits.readUE() ?? 0
            for _ in 0..<min(Int(n), 32) { _ = bits.readUE() }
        }
        guard let maxRefs = bits.readUE() else { return (0, 0) }
        _ = bits.readBit()   // gaps_in_frame_num_value_allowed_flag
        guard let wMinus1 = bits.readUE(), let hMinus1 = bits.readUE() else { return (0, 0) }
        _ = bits.readBit()   // frame_mbs_only_flag

        var w = (Int(wMinus1) + 1) * 16
        var h = (2 - (bits.readBit() ?? 0)) * (Int(hMinus1) + 1) * 16
        _ = maxRefs; _ = chroma; _ = bitDepthLuma; _ = bitDepthChroma
        if w <= 0 || h <= 0 || w > 16384 || h > 16384 { return (0, 0) }
        return (w, h)
    }

    private static func skipScalingList(_ bits: inout BitReader, count: Int) {
        for _ in 0..<count {
            guard let last = bits.readBits(8), let next = bits.readBits(8) else { return }
            var l = last, n = next
            while l != 0 && n != 0 {
                guard let d = bits.readSE() else { return }
                n = (l + d + 256) % 256
                l = n
            }
        }
    }

    // MARK: - 字节工具

    private static func readU16(_ d: Data, _ at: Int) -> UInt16 {
        let b0 = UInt16(d[d.startIndex + at])
        let b1 = UInt16(d[d.startIndex + at + 1])
        return (b0 << 8) | b1
    }

    private static func readU24(_ d: Data, _ at: Int) -> UInt32 {
        var v: UInt32 = 0
        for i in 0..<3 { v = (v << 8) | UInt32(d[d.startIndex + at + i]) }
        return v
    }
}

// MARK: - BitReader

struct BitReader {
    let bytes: [UInt8]
    var bitPos = 0

    init(_ data: Data) { bytes = [UInt8](data) }

    mutating func readBit() -> Int? {
        guard bitPos < bytes.count * 8 else { return nil }
        let b = (bytes[bitPos / 8] >> (7 - UInt(bitPos % 8))) & 1
        bitPos += 1
        return Int(b)
    }

    mutating func readBits(_ n: Int) -> Int? {
        var v = 0
        for _ in 0..<n {
            guard let b = readBit() else { return nil }
            v = (v << 1) | b
        }
        return v
    }

    mutating func readUE() -> Int? {
        var zeros = 0
        while let b = readBit() {
            if b == 1 { break }
            zeros += 1
            if zeros > 31 { return nil }
        }
        if zeros == 0 { return 0 }
        guard let rest = readBits(zeros) else { return nil }
        return (1 << zeros) - 1 + rest
    }

    mutating func readSE() -> Int? {
        guard let k = readUE() else { return nil }
        return (k % 2 == 0) ? -(k / 2) : (k + 1) / 2
    }
}
