import Foundation

// MARK: - 字节写入工具

final class ByteWriter {
    var data = Data()

    func u8(_ v: UInt8) { data.append(v) }
    func u16(_ v: UInt16) { data.append(contentsOf: [UInt8(v >> 8), UInt8(v & 0xFF)]) }
    func u32(_ v: UInt32) {
        data.append(contentsOf: [UInt8((v >> 24) & 0xFF), UInt8((v >> 16) & 0xFF),
                                 UInt8((v >> 8) & 0xFF), UInt8(v & 0xFF)])
    }
    func u64(_ v: UInt64) {
        for i in stride(from: 56, through: 0, by: -8) { data.append(UInt8((v >> UInt64(i)) & 0xFF)) }
    }
    func i32(_ v: Int32) { u32(UInt32(bitPattern: v)) }
    func fourcc(_ s: String) { data.append(contentsOf: Array(s.utf8)) }
    func raw(_ b: Data) { data.append(b) }
    func zeros(_ n: Int) { data.append(contentsOf: [UInt8](repeating: 0, count: n)) }
}

func mp4Box(_ type: String, _ body: Data) -> Data {
    var w = ByteWriter()
    w.u32(UInt32(body.count + 8))
    w.fourcc(type)
    w.raw(body)
    return w.data
}

func mp4FullBox(_ type: String, version: UInt8, flags: UInt32, _ body: Data) -> Data {
    var w = ByteWriter()
    w.u8(version)
    w.u16(UInt16((flags >> 8) & 0xFFFF))
    w.u16(UInt16(flags & 0xFFFF))
    w.raw(body)
    return mp4Box(type, w.data)
}

// MARK: - 采样

struct Mp4Sample {
    let isVideo: Bool
    let data: Data          // 视频为 AVCC(length 前缀)，音频为裸 AAC
    let dtsMs: Int64
    let ctsMs: Int64        // 视频合成时间偏移
    let keyframe: Bool
}

// MARK: - MP4 写出器

/// 把采集到的 H.264(AVCC)/AAC 采样写成标准 MP4（moov 在前，mdat 在后）。
final class MP4Writer {

    private var video: [Mp4Sample] = []
    private var audio: [Mp4Sample] = []
    private var avcC: Data?
    private var asc: Data?
    private var sampleRate = 48000
    private var channels = 2
    private var width = 0
    private var height = 0

    func setVideoConfig(_ avcC: Data, width: Int, height: Int) {
        self.avcC = avcC
        self.width = width
        self.height = height
    }
    func setAudioConfig(_ asc: Data, rate: Int, channels: Int) {
        self.asc = asc
        self.sampleRate = rate
        self.channels = channels
    }
    func addVideo(_ s: Mp4Sample) { video.append(s) }
    func addAudio(_ s: Mp4Sample) { audio.append(s) }

    var hasVideo: Bool { !video.isEmpty && avcC != nil }

    /// 按墙钟时长校准时间轴（差异 >5% 才介入，比例限制 0.5~3 倍）。
    func rescaleToWall(_ wallMs: Int64) {
        let samples = video + audio
        guard !samples.isEmpty else { return }
        let raw = samples.reduce(Int64(0)) { max($0, $1.dtsMs + $1.ctsMs) }
        guard raw > 0, wallMs > 0 else { return }
        let diff = abs(raw - wallMs)
        if diff * 20 <= wallMs { return }   // 差异 ≤5%，不动
        var scale = Double(wallMs) / Double(raw)
        if scale < 0.5 { scale = 0.5 }
        if scale > 3.0 { scale = 3.0 }
        video = video.map { s in
            Mp4Sample(isVideo: true, data: s.data, dtsMs: Int64(Double(s.dtsMs) * scale),
                      ctsMs: Int64(Double(s.ctsMs) * scale), keyframe: s.keyframe)
        }
        audio = audio.map { s in
            Mp4Sample(isVideo: false, data: s.data, dtsMs: Int64(Double(s.dtsMs) * scale),
                      ctsMs: 0, keyframe: false)
        }
    }

    /// 生成完整 MP4 字节。
    func build() throws -> Data {
        guard let avcC = avcC, !video.isEmpty else {
            throw AppError.message("无有效视频流，无法生成 MP4")
        }

        let timescale: Int64 = 1000
        let all = video + audio
        let durationMs = all.reduce(Int64(0)) { max($0, $1.dtsMs + $1.ctsMs) }

        // --- mdat（先算出所有采样数据）---
        var mdat = ByteWriter()
        var videoOffsets: [Int32] = []
        var audioOffsets: [Int32] = []
        for s in video { videoOffsets.append(Int32(mdat.data.count)); mdat.raw(s.data) }
        for s in audio { audioOffsets.append(Int32(mdat.data.count)); mdat.raw(s.data) }
        let mdatBox = mp4Box("mdat", mdat.data)

        // moov 大小依赖 chunk offset；先用一个基准偏移构造，再修正。
        // mdat 数据在 moov 之后：offset = 8(ftyp) + moovSize + 8(mdat header)
        func buildMoov(vBase: Int32, aBase: Int32) -> Data {
            let mvhd = buildMvhd(durationMs: durationMs, timescale: timescale)
            let vtrak = buildTrack(id: 1, isVideo: true, samples: video, avcC: avcC,
                                   asc: nil, timescale: timescale, offsetBase: vBase,
                                   width: width, height: height, sampleRate: sampleRate, channels: channels)
            var traks = vtrak
            if !audio.isEmpty, let asc = asc {
                traks.append(buildTrack(id: 2, isVideo: false, samples: audio, avcC: nil,
                                        asc: asc, timescale: timescale, offsetBase: aBase,
                                        width: width, height: height, sampleRate: sampleRate, channels: channels))
            }
            var m = ByteWriter()
            m.raw(mvhd)
            m.raw(traks)
            return mp4Box("moov", m.data)
        }

        // 迭代两次求稳定的 chunk offset
        var ftyp = buildFtyp()
        var moov = buildMoov(vBase: 0, aBase: 0)
        let mdatHeader: Int32 = 8
        let base = Int32(ftyp.count + moov.count) + mdatHeader
        // 视频偏移从 0 起，音频偏移从视频数据总长起
        let videoBytes = video.reduce(0) { $0 + $1.data.count }
        moov = buildMoov(vBase: base, aBase: base + Int32(videoBytes))
        // 若 moov 长度变化（一般不会，偏移是定长 u32），再修正一次
        let base2 = Int32(ftyp.count + moov.count) + mdatHeader
        moov = buildMoov(vBase: base2, aBase: base2 + Int32(videoBytes))

        var out = ByteWriter()
        out.raw(ftyp)
        out.raw(moov)
        out.raw(mdatBox)
        return out.data
    }

    private func buildFtyp() -> Data {
        var w = ByteWriter()
        w.fourcc("isom")
        w.u32(512)
        w.fourcc("isom")
        w.fourcc("iso2")
        w.fourcc("avc1")
        w.fourcc("mp41")
        return mp4Box("ftyp", w.data)
    }

    private func buildMvhd(durationMs: Int64, timescale: Int64) -> Data {
        var w = ByteWriter()
        w.u32(0)          // creation
        w.u32(0)          // modification
        w.u32(UInt32(timescale))
        w.u32(UInt32(durationMs))
        w.u32(0x00010000) // rate 1.0
        w.u16(0x0100)     // volume 1.0
        w.u16(0)
        w.zeros(8)
        // matrix
        w.u32(0x00010000); w.u32(0); w.u32(0)
        w.u32(0); w.u32(0x00010000); w.u32(0)
        w.u32(0); w.u32(0); w.u32(0x40000000)
        w.zeros(24)
        w.u32(2)          // next track id
        return mp4FullBox("mvhd", version: 0, flags: 0, w.data)
    }

    private func buildTrack(id: UInt32, isVideo: Bool, samples: [Mp4Sample],
                            avcC: Data?, asc: Data?, timescale: Int64, offsetBase: Int32,
                            width: Int, height: Int, sampleRate: Int, channels: Int) -> Data {
        let tkhd = buildTkhd(id: id, isVideo: isVideo,
                             durationMs: samples.reduce(0) { max($0, $1.dtsMs + $1.ctsMs) },
                             width: width, height: height)
        let mdhd = buildMdhd(durationMs: samples.reduce(0) { max($0, $1.dtsMs + $1.ctsMs) },
                             timescale: timescale)
        let hdlr = buildHdlr(isVideo: isVideo)
        let stbl = buildStbl(isVideo: isVideo, samples: samples, avcC: avcC, asc: asc,
                             offsetBase: offsetBase, sampleRate: sampleRate, channels: channels)
        var minf = ByteWriter()
        if isVideo {
            minf.raw(mp4Box("vmhd", {
                var b = ByteWriter(); b.u16(0); b.u16(0); b.u16(0); b.u16(0); return b.data
            }()))
        } else {
            minf.raw(mp4Box("smhd", {
                var b = ByteWriter(); b.u16(0); b.u16(0); return b.data
            }()))
        }
        minf.raw(mp4Box("dinf", {
            var b = ByteWriter()
            b.raw(mp4FullBox("dref", version: 0, flags: 0, {
                var c = ByteWriter(); c.u32(1); c.raw(mp4FullBox("url ", version: 0, flags: 1, Data())); return c.data
            }()))
            return b.data
        }()))
        minf.raw(stbl)

        var mdia = ByteWriter()
        mdia.raw(mdhd); mdia.raw(hdlr); mdia.raw(mp4Box("minf", minf.data))

        var trak = ByteWriter()
        trak.raw(tkhd); trak.raw(mp4Box("mdia", mdia.data))
        return mp4Box("trak", trak.data)
    }

    private func buildTkhd(id: UInt32, isVideo: Bool, durationMs: Int64, width: Int, height: Int) -> Data {
        var w = ByteWriter()
        w.u32(0); w.u32(0)
        w.u32(id)
        w.u32(0)
        w.u32(UInt32(durationMs))
        w.zeros(8)
        w.u16(0); w.u16(0); w.u16(0); w.u16(0)
        w.u32(0x00010000); w.u32(0); w.u32(0)
        w.u32(0); w.u32(0x00010000); w.u32(0)
        w.u32(0); w.u32(0); w.u32(0x40000000)
        w.u32(UInt32(width << 16))
        w.u32(UInt32(height << 16))
        return mp4FullBox("tkhd", version: 0, flags: 7, w.data)
    }

    private func buildMdhd(durationMs: Int64, timescale: Int64) -> Data {
        var w = ByteWriter()
        w.u32(0); w.u32(0)
        w.u32(UInt32(timescale))
        w.u32(UInt32(durationMs))
        w.u16(0x55C4); w.u16(0)   // 'und'
        w.u16(0)
        return mp4FullBox("mdhd", version: 0, flags: 0, w.data)
    }

    private func buildHdlr(isVideo: Bool) -> Data {
        var w = ByteWriter()
        w.u32(0)
        w.fourcc(isVideo ? "vide" : "soun")
        w.zeros(12)
        w.raw(Array((isVideo ? "VideoHandler" : "SoundHandler").utf8) + [0])
        return mp4FullBox("hdlr", version: 0, flags: 0, w.data)
    }

    private func buildStbl(isVideo: Bool, samples: [Mp4Sample], avcC: Data?, asc: Data?,
                           offsetBase: Int32, sampleRate: Int, channels: Int) -> Data {
        // stsd
        var stsdBody = ByteWriter()
        stsdBody.u32(1)
        if isVideo {
            var avc1 = ByteWriter()
            avc1.zeros(6); avc1.u16(1)
            avc1.zeros(16)
            avc1.u16(UInt16(width)); avc1.u16(UInt16(height))
            avc1.u32(0x00480000); avc1.u32(0x00480000)
            avc1.u32(0); avc1.u16(1)
            avc1.zeros(32)
            avc1.u16(0x0018)
            avc1.i32(-1)
            avc1.raw(mp4Box("avcC", avcC!))
            stsdBody.raw(mp4Box("avc1", avc1.data))
        } else {
            var mp4a = ByteWriter()
            mp4a.zeros(6); mp4a.u16(1)
            mp4a.zeros(8)
            mp4a.u16(UInt16(channels))
            mp4a.u16(16)
            mp4a.u16(0); mp4a.u16(0)
            mp4a.u32(UInt32(sampleRate << 16))
            // esds
            var esds = ByteWriter()
            esds.u32(0)
            esds.u8(0x03); esds.u8(0x19); esds.u8(0); esds.u8(0); esds.u8(0)
            esds.u8(0x04); esds.u8(0x11); esds.u8(0x40); esds.u8(0x15); esds.u8(0); esds.u8(0)
            esds.u32(UInt32(sampleRate)); esds.u32(UInt32(sampleRate * channels * 2))
            esds.u8(0x05); esds.u8(UInt8((asc?.count ?? 0) & 0xFF)); esds.raw(asc ?? Data())
            esds.u8(0x06); esds.u8(1)
            mp4a.raw(mp4FullBox("esds", version: 0, flags: 0, esds.data))
            stsdBody.raw(mp4Box("mp4a", mp4a.data))
        }
        let stsd = mp4FullBox("stsd", version: 0, flags: 0, stsdBody.data)

        // stts：连续相同 delta 合并
        let stts = buildStts(samples: samples)
        // ctts（仅视频，记录合成偏移）
        var cttsBox = Data()
        if isVideo {
            cttsBox = buildCtts(samples: samples)
        }
        // stsc：每个 sample 一个 chunk
        var stscBody = ByteWriter()
        stscBody.u32(1)
        stscBody.u32(1); stscBody.u32(1); stscBody.u32(1)
        let stsc = mp4FullBox("stsc", version: 0, flags: 0, stscBody.data)

        // stsz
        var stszBody = ByteWriter()
        stszBody.u32(0)
        stszBody.u32(UInt32(samples.count))
        for s in samples { stszBody.u32(UInt32(s.data.count)) }
        let stsz = mp4FullBox("stsz", version: 0, flags: 0, stszBody.data)

        // stco（每个 sample 一个 chunk offset）
        var stcoBody = ByteWriter()
        stcoBody.u32(UInt32(samples.count))
        var offset = offsetBase
        for s in samples {
            stcoBody.u32(UInt32(offset))
            offset += Int32(s.data.count)
        }
        let stco = mp4FullBox("stco", version: 0, flags: 0, stcoBody.data)

        var w = ByteWriter()
        w.raw(stsd); w.raw(stts)
        if isVideo { w.raw(cttsBox) }
        w.raw(stsc); w.raw(stsz); w.raw(stco)
        return mp4Box("stbl", w.data)
    }

    private func buildStts(samples: [Mp4Sample]) -> Data {
        var entries: [(UInt32, UInt32)] = []
        for (i, s) in samples.enumerated() {
            let delta = i + 1 < samples.count ? samples[i + 1].dtsMs - s.dtsMs : 0
            let d = UInt32(max(0, delta))
            if let last = entries.last, last.0 == d {
                entries[entries.count - 1] = (d, last.1 + 1)
            } else {
                entries.append((d, 1))
            }
        }
        var w = ByteWriter()
        w.u32(UInt32(entries.count))
        for e in entries { w.u32(e.0); w.u32(e.1) }
        return mp4FullBox("stts", version: 0, flags: 0, w.data)
    }

    private func buildCtts(samples: [Mp4Sample]) -> Data {
        var entries: [(UInt32, UInt32)] = []
        for s in samples {
            let o = UInt32(max(0, s.ctsMs))
            if let last = entries.last, last.0 == o {
                entries[entries.count - 1] = (o, last.1 + 1)
            } else {
                entries.append((o, 1))
            }
        }
        var w = ByteWriter()
        w.u32(UInt32(entries.count))
        for e in entries { w.u32(e.0); w.u32(e.1) }
        return mp4FullBox("ctts", version: 0, flags: 0, w.data)
    }
}
