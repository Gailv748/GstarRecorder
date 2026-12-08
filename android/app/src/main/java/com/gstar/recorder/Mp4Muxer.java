package com.gstar.recorder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 极简 MP4 封装器（muxer）。
 *
 * 只做「容器重写」：把已经解析出来的 H.264/AVC + AAC 裸 sample 按 MP4 box 规范打包，
 * 视频/音频数据一个字节都不重新编码，画质与原始直播流完全一致。
 *
 * 设计要点：
 *  · moov 放在文件头部（等价 faststart），边下边播、微信/系统播放器兼容性最好；
 *  · 两遍式：先收集 sample 元数据算出精确 box 长度与 chunk 偏移，再流式写 mdat，
 *    因此不需要把整个视频缓存进内存，也不需要可 seek 的输出流（SAF / ContentResolver 也能写）；
 *  · 偏移一律用 co64（64 位），支持超过 4 GB 的长录制。
 */
public final class Mp4Muxer {

    /** 由调用方在第二遍把 sample 的原始字节依次写入输出流。 */
    public interface PayloadWriter {
        void write(OutputStream out) throws IOException;
    }

    public static final class Sample {
        public final int size;
        public final long pts;      // 解码时间 DTS，单位：该 track 的 timescale
        public final boolean sync;
        public final long cts;      // 显示时间偏移 PTS-DTS（B 帧），用于 ctts
        public Sample(int size, long pts, boolean sync) { this(size, pts, sync, 0); }
        public Sample(int size, long pts, boolean sync, long cts) {
            this.size = size; this.pts = pts; this.sync = sync; this.cts = cts;
        }
    }

    private final List<Sample> video = new ArrayList<Sample>();
    private final List<Sample> audio = new ArrayList<Sample>();
    /** 全局写入顺序：{0=视频, 1=音频, 该轨内序号}，保证 mdat 与 co64 偏移严格一致。 */
    private final List<int[]> order = new ArrayList<int[]>();
    private byte[] avcC = null;                 // AVCDecoderConfigurationRecord
    private byte[] asc = null;                  // AudioSpecificConfig
    private int width = 0, height = 0;
    private int sampleRate = 48000, channels = 2;
    private static final int VIDEO_TIMESCALE = 1000;   // 视频以毫秒为刻度
    private static final int AAC_FRAME_SAMPLES = 1024;

    public void setVideo(byte[] avcConfig, int w, int h) {
        this.avcC = avcConfig;
        this.width = w; this.height = h;
    }

    public void setAudio(byte[] audioSpecificConfig, int rate, int ch) {
        this.asc = audioSpecificConfig;
        if (rate > 0) this.sampleRate = rate;
        if (ch > 0) this.channels = ch;
    }

    public void addVideo(int size, long dtsMs, boolean sync) {
        addVideo(size, dtsMs, sync, 0);
    }

    public void addVideo(int size, long dtsMs, boolean sync, long ctsMs) {
        if (size <= 0) return;
        order.add(new int[]{0, video.size()});
        video.add(new Sample(size, dtsMs, sync, ctsMs));
    }

    public void addAudio(int size, long ptsMs) {
        if (size <= 0) return;
        order.add(new int[]{1, audio.size()});
        audio.add(new Sample(size, ptsMs, false));
    }

    public boolean hasVideo() { return avcC != null && !video.isEmpty(); }
    public boolean hasAudio() { return asc != null && !audio.isEmpty(); }
    public int videoCount() { return video.size(); }
    public int audioCount() { return audio.size(); }

    /** 输出完整 MP4。返回值 moov 长度，便于校验。 */
    public int writeTo(OutputStream out, PayloadWriter payload) throws IOException {
        if (!hasVideo()) throw new IOException("没有可封装的 H.264 视频轨");

        byte[] ftyp = ftyp();
        long[] vOff = new long[video.size()];
        long[] aOff = new long[audio.size()];
        long mdatPayload = 0;
        for (Sample s : video) mdatPayload += s.size;
        for (Sample s : audio) mdatPayload += s.size;

        // mdat 头：小于 4GB 用 8 字节，超过用 largesize 16 字节
        int mdatHeader = (mdatPayload + 8 <= 0xFFFFFFFFL) ? 8 : 16;

        // 第一遍：用占位偏移构造 moov，得到它的精确长度
        byte[] probe = moov(new long[video.size()], new long[audio.size()]);
        int moovLen = probe.length;
        long dataStart = ftyp.length + moovLen + mdatHeader;

        long cursor = dataStart;
        for (int[] e : order) {
            Sample s = e[0] == 0 ? video.get(e[1]) : audio.get(e[1]);
            if (e[0] == 0) vOff[e[1]] = cursor; else aOff[e[1]] = cursor;
            cursor += s.size;
        }

        byte[] moov = moov(vOff, aOff);
        if (moov.length != moovLen) {
            throw new IOException("moov 长度不稳定，放弃封装");
        }

        out.write(ftyp);
        out.write(moov);
        writeMdatHeader(out, mdatPayload + mdatHeader, mdatHeader);
        payload.write(out);
        out.flush();
        return moovLen;
    }

    private static void writeMdatHeader(OutputStream out, long total, int header) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(header);
        if (header == 8) {
            u32(b, (int) total);
            fourcc(b, "mdat");
        } else {
            u32(b, 1);
            fourcc(b, "mdat");
            u64(b, total);
        }
        b.writeTo(out);
    }

    /* ---------------- moov ---------------- */

    private byte[] moov(long[] vOff, long[] aOff) {
        long duration = movieDuration();
        ByteArrayOutputStream kids = new ByteArrayOutputStream();
        write(kids, mvhd(duration));
        write(kids, videoTrack(vOff, duration));
        if (hasAudio()) write(kids, audioTrack(aOff, duration));
        return box("moov", kids.toByteArray());
    }

    private long movieDuration() {
        long d = trackDuration(video, VIDEO_TIMESCALE);
        if (hasAudio()) d = Math.max(d, trackDurationMs(audio));
        return Math.max(d, 1);
    }

    private long trackDuration(List<Sample> s, int timescale) {
        if (s.isEmpty()) return 0;
        long maxPts = 0;
        for (Sample x : s) maxPts = Math.max(maxPts, x.pts + x.cts);
        return maxPts + lastDelta(s, timescale);
    }

    private long trackDurationMs(List<Sample> s) {
        if (s.isEmpty()) return 0;
        // 音频 pts 以采样率为刻度，换算成毫秒
        long last = s.get(s.size() - 1).pts + lastAudioDelta(s);
        return last * 1000L / sampleRate;
    }

    private static long lastDelta(List<Sample> s, int timescale) {
        if (s.size() < 2) return timescale == VIDEO_TIMESCALE ? 40 : 1024;
        long d = s.get(s.size() - 1).pts - s.get(s.size() - 2).pts;
        return d > 0 ? d : 1;
    }

    private static long lastAudioDelta(List<Sample> s) {
        if (s.size() < 2) return AAC_FRAME_SAMPLES;
        long d = s.get(s.size() - 1).pts - s.get(s.size() - 2).pts;
        return d > 0 ? d : AAC_FRAME_SAMPLES;
    }

    private byte[] mvhd(long durationMs) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0);                       // version + flags
        u32(b, 0); u32(b, 0);           // creation / modification
        u32(b, VIDEO_TIMESCALE);
        u32(b, (int) Math.min(durationMs, 0xFFFFFFFFL));
        u32(b, 0x00010000);             // rate 1.0
        u16(b, 0x0100);                 // volume 1.0
        u16(b, 0);
        u64(b, 0);                      // reserved
        matrix(b);
        for (int i = 0; i < 6; i++) u32(b, 0);   // pre_defined
        u32(b, hasAudio() ? 3 : 2);     // next_track_ID
        return box("mvhd", b.toByteArray());
    }

    private byte[] videoTrack(long[] off, long durationMs) {
        ByteArrayOutputStream tkhd = new ByteArrayOutputStream();
        u32(tkhd, 0x00000007);          // version 0 + flags(enabled|inMovie|inPreview)
        u32(tkhd, 0); u32(tkhd, 0);
        u32(tkhd, 1);                   // track_ID
        u32(tkhd, 0);
        u32(tkhd, (int) Math.min(durationMs, 0xFFFFFFFFL));
        u64(tkhd, 0);
        u16(tkhd, 0); u16(tkhd, 0);     // layer / alternate_group
        u16(tkhd, 0); u16(tkhd, 0);     // volume 0 / reserved
        matrix(tkhd);
        u32(tkhd, width << 16);
        u32(tkhd, height << 16);

        long dur = trackDuration(video, VIDEO_TIMESCALE);
        ByteArrayOutputStream mdhd = new ByteArrayOutputStream();
        u32(mdhd, 0); u32(mdhd, 0); u32(mdhd, 0);
        u32(mdhd, VIDEO_TIMESCALE);
        u32(mdhd, (int) Math.min(dur, 0xFFFFFFFFL));
        u16(mdhd, 0x55C4); u16(mdhd, 0);   // language "und"

        ByteArrayOutputStream stbl = stbl(true, video, off, dur);
        ByteArrayOutputStream minf = new ByteArrayOutputStream();
        write(minf, vmhd()); write(minf, dinf()); write(minf, stbl.toByteArray());

        ByteArrayOutputStream mdia = new ByteArrayOutputStream();
        write(mdia, box("mdhd", mdhd.toByteArray()));
        write(mdia, hdlr("vide", "VideoHandler"));
        write(mdia, box("minf", minf.toByteArray()));

        ByteArrayOutputStream trak = new ByteArrayOutputStream();
        write(trak, box("tkhd", tkhd.toByteArray()));
        write(trak, box("mdia", mdia.toByteArray()));
        return box("trak", trak.toByteArray());
    }

    private byte[] audioTrack(long[] off, long durationMs) {
        ByteArrayOutputStream tkhd = new ByteArrayOutputStream();
        u32(tkhd, 0x00000007);
        u32(tkhd, 0); u32(tkhd, 0);
        u32(tkhd, 2);
        u32(tkhd, 0);
        u32(tkhd, (int) Math.min(durationMs, 0xFFFFFFFFL));
        u64(tkhd, 0);
        u16(tkhd, 0); u16(tkhd, 0);
        u16(tkhd, 0x0100); u16(tkhd, 0);   // volume 1.0
        matrix(tkhd);
        u32(tkhd, 0); u32(tkhd, 0);

        long dur = trackDuration(audio, sampleRate);
        ByteArrayOutputStream mdhd = new ByteArrayOutputStream();
        u32(mdhd, 0); u32(mdhd, 0); u32(mdhd, 0);
        u32(mdhd, sampleRate);
        u32(mdhd, (int) Math.min(dur, 0xFFFFFFFFL));
        u16(mdhd, 0x55C4); u16(mdhd, 0);

        ByteArrayOutputStream stbl = stbl(false, audio, off, dur);
        ByteArrayOutputStream minf = new ByteArrayOutputStream();
        write(minf, smhd()); write(minf, dinf()); write(minf, stbl.toByteArray());

        ByteArrayOutputStream mdia = new ByteArrayOutputStream();
        write(mdia, box("mdhd", mdhd.toByteArray()));
        write(mdia, hdlr("soun", "SoundHandler"));
        write(mdia, box("minf", minf.toByteArray()));

        ByteArrayOutputStream trak = new ByteArrayOutputStream();
        write(trak, box("tkhd", tkhd.toByteArray()));
        write(trak, box("mdia", mdia.toByteArray()));
        return box("trak", trak.toByteArray());
    }

    /* ---------------- stbl ---------------- */

    private ByteArrayOutputStream stbl(boolean isVideo, List<Sample> samples,
                                       long[] off, long dur) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        write(b, stsd(isVideo));
        write(b, stts(samples));
        if (isVideo) {
            if (hasCts(samples)) write(b, ctts(samples));
            write(b, stss(samples));
        }
        write(b, stsc(samples.size()));
        write(b, stsz(samples));
        write(b, co64(off));
        return b;
    }

    private byte[] stsd(boolean isVideo) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u32(b, 1);   // version+flags / entry_count
        write(b, isVideo ? avc1() : mp4a());
        return box("stsd", b.toByteArray());
    }

    private byte[] avc1() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) u8(b, 0);      // reserved
        u16(b, 1);                                  // data_reference_index
        u16(b, 0); u16(b, 0);
        for (int i = 0; i < 3; i++) u32(b, 0);      // pre_defined
        u16(b, width); u16(b, height);
        u32(b, 0x00480000); u32(b, 0x00480000);     // 72 dpi
        u32(b, 0);
        u16(b, 1);                                  // frame_count
        for (int i = 0; i < 32; i++) u8(b, 0);      // compressorname
        u16(b, 0x0018); u16(b, 0xFFFF);             // depth
        write(b, box("avcC", avcC));
        return box("avc1", b.toByteArray());
    }

    private byte[] mp4a() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) u8(b, 0);
        u16(b, 1);
        u32(b, 0); u32(b, 0);                       // reserved
        u16(b, channels);
        u16(b, 16);                                 // sample size
        u16(b, 0); u16(b, 0);                       // pre_defined / reserved
        u32(b, (sampleRate & 0xFFFF) << 16);        // 16.16 定点
        write(b, esds());
        return box("mp4a", b.toByteArray());
    }

    /** ES descriptor → DecoderConfigDescriptor → DecoderSpecificInfo(AudioSpecificConfig)。 */
    private byte[] esds() {
        ByteArrayOutputStream dsi = new ByteArrayOutputStream();
        u8(dsi, 0x05);                       // DecSpecificInfoTag
        u8(dsi, asc.length);
        write(dsi, asc);

        ByteArrayOutputStream dec = new ByteArrayOutputStream();
        u8(dec, 0x04);                      // DecoderConfigDescrTag
        u8(dec, 13 + dsi.size());
        u8(dec, 0x40);                      // objectTypeIndication: MPEG-4 AAC
        u8(dec, 0x15);                      // streamType: audio
        u8(dec, 0); u8(dec, 0); u8(dec, 0);  // bufferSizeDB
        u32(dec, 0); u32(dec, 0);           // max / avg bitrate
        write(dec, dsi.toByteArray());

        ByteArrayOutputStream sl = new ByteArrayOutputStream();
        u8(sl, 0x06); u8(sl, 1); u8(sl, 0x02);

        ByteArrayOutputStream es = new ByteArrayOutputStream();
        u8(es, 0x03);                       // ES_DescrTag
        u8(es, 3 + dec.size() + sl.size());
        u16(es, 0);                         // ES_ID
        u8(es, 0);                          // flags
        write(es, dec.toByteArray());
        write(es, sl.toByteArray());

        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0);                          // version + flags
        write(b, es.toByteArray());
        return box("esds", b.toByteArray());
    }

    private byte[] stts(List<Sample> s) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int entries = 0;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        long prev = -1, run = 0;
        for (int i = 0; i < s.size(); i++) {
            long delta = delta(s, i);
            if (prev >= 0 && delta == prev) { run++; continue; }
            if (prev >= 0) { u32(body, (int) run); u32(body, (int) prev); entries++; }
            prev = delta; run = 1;
        }
        if (prev >= 0) { u32(body, (int) run); u32(body, (int) prev); entries++; }
        u32(b, 0); u32(b, entries);
        write(b, body.toByteArray());
        return box("stts", b.toByteArray());
    }

    private long delta(List<Sample> s, int i) {
        if (i + 1 < s.size()) {
            long d = s.get(i + 1).pts - s.get(i).pts;
            if (d > 0 && d < 0xFFFFFFFFL) return d;
        }
        return 1;
    }

    private static boolean hasCts(List<Sample> s) {
        for (Sample x : s) if (x.cts != 0) return true;
        return false;
    }

    /** ctts version 1：offset 为有符号值，表示 PTS - DTS（B 帧重排序）。 */
    private byte[] ctts(List<Sample> s) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int entries = 0;
        long prev = Long.MIN_VALUE, run = 0;
        for (int i = 0; i < s.size(); i++) {
            long c = s.get(i).cts;
            if (prev != Long.MIN_VALUE && c == prev) { run++; continue; }
            if (prev != Long.MIN_VALUE) { u32(body, (int) run); u32(body, (int) prev); entries++; }
            prev = c; run = 1;
        }
        if (prev != Long.MIN_VALUE) { u32(body, (int) run); u32(body, (int) prev); entries++; }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 1);              // version = 1 → 有符号 offset
        u32(b, entries);
        write(b, body.toByteArray());
        return box("ctts", b.toByteArray());
    }

    private byte[] stss(List<Sample> s) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int n = 0;
        for (int i = 0; i < s.size(); i++) {
            if (s.get(i).sync) { n++; u32(body, i + 1); }
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u32(b, n);
        write(b, body.toByteArray());
        return box("stss", b.toByteArray());
    }

    private byte[] stsc(int count) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u32(b, count == 0 ? 0 : 1);
        if (count > 0) { u32(b, 1); u32(b, 1); u32(b, 1); }
        return box("stsc", b.toByteArray());
    }

    private byte[] stsz(List<Sample> s) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u32(b, 0); u32(b, s.size());
        for (Sample x : s) u32(b, x.size);
        return box("stsz", b.toByteArray());
    }

    private byte[] co64(long[] off) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u32(b, off.length);
        for (long o : off) u64(b, o);
        return box("co64", b.toByteArray());
    }

    /* ---------------- 小 box ---------------- */

    private byte[] vmhd() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 1); u16(b, 0); u16(b, 0); u16(b, 0); u16(b, 0);
        return box("vmhd", b.toByteArray());
    }

    private byte[] smhd() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u16(b, 0); u16(b, 0);
        return box("smhd", b.toByteArray());
    }

    private byte[] dinf() {
        ByteArrayOutputStream url = new ByteArrayOutputStream();
        u32(url, 1);                       // self-contained
        ByteArrayOutputStream ref = new ByteArrayOutputStream();
        u32(ref, 0); u32(ref, 1);
        write(ref, box("url ", url.toByteArray()));
        return box("dinf", box("dref", ref.toByteArray()));
    }

    private byte[] hdlr(String type, String name) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u32(b, 0); u32(b, 0);
        fourcc(b, type);
        for (int i = 0; i < 3; i++) u32(b, 0);
        try { b.write(name.getBytes("UTF-8")); } catch (Exception ignored) {}
        u8(b, 0);
        return box("hdlr", b.toByteArray());
    }

    private byte[] ftyp() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        fourcc(b, "isom");
        u32(b, 0x00000200);
        fourcc(b, "isom"); fourcc(b, "iso2"); fourcc(b, "avc1"); fourcc(b, "mp41");
        return box("ftyp", b.toByteArray());
    }

    private static void matrix(ByteArrayOutputStream b) {
        u32(b, 0x00010000); u32(b, 0); u32(b, 0);
        u32(b, 0); u32(b, 0x00010000); u32(b, 0);
        u32(b, 0); u32(b, 0); u32(b, 0x40000000);
    }

    /* ---------------- 字节工具 ---------------- */

    private static byte[] box(String type, byte[]... parts) {
        int len = 8;
        for (byte[] p : parts) len += p.length;
        ByteArrayOutputStream b = new ByteArrayOutputStream(len);
        u32(b, len);
        fourcc(b, type);
        for (byte[] p : parts) write(b, p);
        return b.toByteArray();
    }

    private static void write(ByteArrayOutputStream b, byte[] p) { b.write(p, 0, p.length); }

    private static void u8(ByteArrayOutputStream b, int v) { b.write(v & 0xFF); }

    private static void u16(ByteArrayOutputStream b, int v) {
        b.write((v >>> 8) & 0xFF); b.write(v & 0xFF);
    }

    private static void u32(ByteArrayOutputStream b, long v) {
        b.write((int) (v >>> 24) & 0xFF);
        b.write((int) (v >>> 16) & 0xFF);
        b.write((int) (v >>> 8) & 0xFF);
        b.write((int) v & 0xFF);
    }

    private static void u64(ByteArrayOutputStream b, long v) {
        u32(b, v >>> 32); u32(b, v & 0xFFFFFFFFL);
    }

    private static void fourcc(ByteArrayOutputStream b, String s) {
        for (int i = 0; i < 4; i++) b.write(s.charAt(i) & 0xFF);
    }
}
