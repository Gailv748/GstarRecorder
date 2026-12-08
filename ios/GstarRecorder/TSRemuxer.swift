import Foundation

/// MPEG-TS 解析 + 无损转 MP4。H.264/AAC 不重编码。
enum TSRemuxer {

    static func remux(data: Data, out: FileHandle, wallMs: Int64) throws -> Int {
        let writer = MP4Writer()
        try parseTS(data, writer: writer)
        guard writer.hasVideo else { throw AppError.message("TS 中没有 H.264 视频流") }
        writer.rescaleToWall(wallMs)
        let mp4 = try writer.build()
        out.write(mp4)
        return mp4.count
    }

    // MARK: - TS 解析

    private static func parseTS(_ d: Data, writer: MP4Writer) throws {
        let count = d.count / 188
        guard count > 0 else { throw AppError.message("不是有效的 TS 文件") }

        var videoPID = -1
        var audioPID = -1
        var pmtPID = -1
        var videoBuf = Data()
        var audioBuf = Data()
        var lastVT = Int64(-1)
        var lastAT = Int64(-1)

        for i in 0..<count {
            let pkt = d.subdata(in: (i * 188)..<(i * 188 + 188))
            guard pkt[pkt.startIndex] == 0x47 else { continue }
            let pid = Int((UInt16(pkt[pkt.startIndex + 1]) & 0x1F) << 8 | UInt16(pkt[pkt.startIndex + 2]))
            let pusi = (pkt[pkt.startIndex + 1] & 0x40) != 0
            let afc = (pkt[pkt.startIndex + 3] >> 4) & 0x03

            var payloadStart = 4
            if afc == 2 || afc == 3 {
                let afLen = Int(pkt[pkt.startIndex + 4])
                payloadStart += 1 + afLen
            }
            guard payloadStart < 188 else { continue }
            let payload = pkt.subdata(in: payloadStart..<188)

            if pid == 0 {
                // PAT → 找 PMT
                if pusi, let p = parsePAT(payload) { pmtPID = p }
            } else if pid == pmtPID {
                if pusi, let (v, a) = parsePMT(payload) {
                    if videoPID < 0 { videoPID = v }
                    if audioPID < 0 { audioPID = a }
                }
            } else if pid == videoPID {
                appendPES(payload, pusi: pusi, buffer: &videoBuf) { pes in
                    handleVideo(pes, writer: writer, lastTS: &lastVT)
                }
            } else if pid == audioPID {
                appendPES(payload, pusi: pusi, buffer: &audioBuf) { pes in
                    handleAudio(pes, writer: writer, lastTS: &lastAT)
                }
            }
        }
    }

    private static func parsePAT(_ p: Data) -> Int? {
        guard p.count > 8 else { return nil }
        let ptr = Int(p[p.startIndex])
        var idx = p.startIndex + 1 + ptr
        guard idx + 8 <= p.endIndex else { return nil }
        let tableID = p[idx]; idx += 1
        guard tableID == 0 else { return nil }
        idx += 2   // section length
        idx += 4   // transport id + version
        guard idx + 4 <= p.endIndex else { return nil }
        idx += 2   // section number
        // program entries
        while idx + 4 <= p.endIndex {
            let prog = (UInt16(p[idx]) << 8) | UInt16(p[idx + 1])
            let pid = (UInt16(p[idx + 2]) & 0x1F) << 8 | UInt16(p[idx + 3])
            if prog > 0 { return Int(pid) }
            idx += 4
        }
        return nil
    }

    private static func parsePMT(_ p: Data) -> (Int, Int)? {
        guard p.count > 12 else { return nil }
        let ptr = Int(p[p.startIndex])
        var idx = p.startIndex + 1 + ptr
        guard idx < p.endIndex else { return nil }
        let tableID = p[idx]; idx += 1
        guard tableID == 2 else { return nil }
        let secLen = (Int(p[idx]) << 8) | Int(p[idx + 1]); idx += 2
        idx += 6   // program number + version + section
        guard idx + 4 <= p.endIndex else { return nil }
        let pcrPID = (Int(p[idx + 1]) & 0x1F) << 8 | Int(p[idx + 2]); idx += 3
        _ = pcrPID
        let progInfoLen = Int(p[idx]) & 0x0F; idx += 1 + progInfoLen
        let end = min(p.startIndex + 3 + secLen, p.endIndex)

        var video = -1, audio = -1
        while idx + 5 <= end {
            let streamType = p[idx]
            let ePID = (Int(p[idx + 1]) & 0x1F) << 8 | Int(p[idx + 2])
            let esInfoLen = Int(p[idx + 3]) & 0x0F
            if streamType == 0x1B && video < 0 { video = ePID }
            else if (streamType == 0x0F || streamType == 0x11) && audio < 0 { audio = ePID }
            idx += 5 + esInfoLen
        }
        return (video >= 0 ? video : -1, audio >= 0 ? audio : -1)
    }

    private static func appendPES(_ payload: Data, pusi: Bool, buffer: inout Data,
                                  onComplete: (Data) -> Void) {
        if pusi {
            if !buffer.isEmpty { onComplete(buffer) }
            buffer = Data()
        }
        buffer.append(payload)
    }

    private static func pesPayload(_ pes: Data) -> (Data, Int64)? {
        guard pes.count >= 6, pes[0] == 0, pes[1] == 0, pes[2] == 1 else { return nil }
        let headerLen = Int(pes[8])
        guard 9 + headerLen <= pes.count else { return nil }
        // PTS / DTS
        var pts: Int64 = 0
        if headerLen >= 5 {
            let flags = pes[7]
            if (flags & 0x80) != 0 {
                pts = readTimestamp(pes, 9)
            }
        }
        return (pes.subdata(in: (9 + headerLen)..<pes.endIndex), pts)
    }

    private static func readTimestamp(_ d: Data, _ at: Int) -> Int64 {
        guard at + 5 <= d.count else { return 0 }
        let b0 = UInt64(d[d.startIndex + at])
        let b1 = UInt64(d[d.startIndex + at + 1])
        let b2 = UInt64(d[d.startIndex + at + 2])
        let b3 = UInt64(d[d.startIndex + at + 3])
        let b4 = UInt64(d[d.startIndex + at + 4])
        let v = ((b0 >> 1) & 0x07) << 30 | (b1 << 22) | ((b2 >> 1) << 15) |
                (b3 << 7) | ((b4 >> 1) & 0x7F)
        return Int64(v)
    }

    private static func handleVideo(_ pes: Data, writer: MP4Writer, lastTS: inout Int64) {
        guard let (payload, rawPTS) = pesPayload(pes) else { return }
        let ptsMs = rawPTS / 90
        var pos = 0
        let bytes = [UInt8](payload)
        var keyframe = false

        while pos + 4 <= bytes.count {
            let startCodeLen: Int
            if bytes[pos] == 0 && bytes[pos + 1] == 0 && bytes[pos + 2] == 0 && bytes[pos + 3] == 1 {
                startCodeLen = 4
            } else if pos + 3 <= bytes.count && bytes[pos] == 0 && bytes[pos + 1] == 0 && bytes[pos + 2] == 1 {
                startCodeLen = 3
            } else {
                pos += 1
                continue
            }
            let naluStart = pos + startCodeLen
            var next = naluStart
            var found = false
            while next + 3 <= bytes.count {
                if bytes[next] == 0 && bytes[next + 1] == 0 &&
                   (bytes[next + 2] == 1 || (next + 3 <= bytes.count && bytes[next + 2] == 0 && bytes[next + 3] == 1)) {
                    found = true
                    break
                }
                next += 1
            }
            let naluEnd = found ? next : bytes.count
            guard naluEnd > naluStart else { pos = naluEnd; continue }

            let nalu = Array(bytes[naluStart..<naluEnd])
            let type = nalu[0] & 0x1F
            if type == 7 {
                writer.setVideoConfig(buildAVCC(from: bytes), width: 0, height: 0)
            }
            if type == 1 || type == 5 {
                if type == 5 { keyframe = true }
                var dts = ptsMs
                if lastTS >= 0 && (dts <= lastTS || dts - lastTS > 3000) { dts = lastTS + 40 }
                lastTS = dts
                // 把 AnnexB 的多个 NALU 打包为一帧（4 字节长度前缀）
                writer.addVideo(Mp4Sample(isVideo: true, data: buildAVCC(from: bytes),
                                           dtsMs: dts, ctsMs: 0, keyframe: keyframe))
                break
            }
            pos = naluEnd
        }
    }

    /// 收集当前访问单元里所有 NALU，转成 AVCC（4 字节长度前缀）
    private static func buildAVCC(from bytes: [UInt8]) -> Data {
        var out = ByteWriter()
        var pos = 0
        while pos + 3 <= bytes.count {
            var startLen = 0
            if bytes[pos] == 0 && bytes[pos + 1] == 0 && bytes[pos + 2] == 1 { startLen = 3 }
            else if pos + 4 <= bytes.count && bytes[pos] == 0 && bytes[pos + 1] == 0 &&
                    bytes[pos + 2] == 0 && bytes[pos + 3] == 1 { startLen = 4 }
            if startLen == 0 { pos += 1; continue }
            let naluStart = pos + startLen
            var next = naluStart
            var found = false
            while next + 2 < bytes.count {
                if bytes[next] == 0 && bytes[next + 1] == 0 &&
                   (bytes[next + 2] == 1 || (next + 3 < bytes.count && bytes[next + 2] == 0 && bytes[next + 3] == 1)) {
                    found = true; break
                }
                next += 1
            }
            let naluEnd = found ? next : bytes.count
            if naluEnd > naluStart {
                out.u32(UInt32(naluEnd - naluStart))
                out.raw(Data(bytes[naluStart..<naluEnd]))
            }
            pos = naluEnd
        }
        return out.data
    }

    private static func handleAudio(_ pes: Data, writer: MP4Writer, lastTS: inout Int64) {
        guard let (payload, rawPTS) = pesPayload(pes) else { return }
        var ptsMs = rawPTS / 90
        // 去掉 ADTS header，写裸 AAC
        var pos = 0
        let b = [UInt8](payload)
        while pos + 7 <= b.count {
            if b[pos] == 0xFF && (b[pos + 1] & 0xF0) == 0xF0 {
                let profile = (b[pos + 2] >> 6) & 0x03
                let rateIdx = (b[pos + 2] >> 2) & 0x0F
                let channelCfg = ((b[pos + 2] & 0x01) << 2) | ((b[pos + 3] >> 6) & 0x03)
                let frameLen = (Int(b[pos + 3] & 0x03) << 11) | (Int(b[pos + 4]) << 3) | (Int(b[pos + 5]) >> 5)
                let headerLen = 7
                if frameLen > headerLen && pos + frameLen <= b.count {
                    let asc = buildASC(profile: profile, rateIdx: rateIdx, channelCfg: channelCfg)
                    writer.setAudioConfig(asc, rate: adtsRate(rateIdx), channels: max(1, Int(channelCfg)))
                    if lastTS >= 0 && (ptsMs <= lastTS || ptsMs - lastTS > 3000) { ptsMs = lastTS + 21 }
                    lastTS = ptsMs
                    writer.addAudio(Mp4Sample(isVideo: false,
                                              data: Data(b[(pos + headerLen)..<(pos + frameLen)]),
                                              dtsMs: ptsMs, ctsMs: 0, keyframe: false))
                    pos += frameLen
                    continue
                }
            }
            pos += 1
        }
    }

    private static func adtsRate(_ idx: Int) -> Int {
        let rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                     16000, 12000, 11025, 8000, 7350, 0, 0, 0]
        return idx < rates.count ? rates[idx] : 48000
    }

    private static func buildASC(profile: Int, rateIdx: Int, channelCfg: Int) -> Data {
        let freqIdx = rateIdx < 12 ? rateIdx : 4
        var w = ByteWriter()
        w.u8(UInt8((profile + 1) << 3 | (freqIdx >> 1)))
        w.u8(UInt8(((freqIdx & 0x01) << 7) | (UInt8(channelCfg) << 3)))
        return w.data
    }
}
