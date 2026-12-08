package com.gstar.recorder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * FLV → MP4 无损封装转换（remux）。
 *
 * 不解码、不重编码：FLV 的 AVC NALU 已经是 4 字节长度前缀（AVCC）格式，
 * 与 MP4 的 avc1 sample 格式完全一致；AAC 裸帧也与 mp4a sample 一致，
 * 因此这里只是「换个盒子装」，视频音频比特流逐字节原样保留。
 *
 * 采用两遍扫描：第一遍只收集元数据（大小 / 时间戳 / 是否关键帧），
 * 第二遍流式写出原始 payload。全程不需要把视频读进内存，也不需要可 seek 的输出流。
 */
public final class FlvRemuxer {

    public interface Source {
        InputStream open() throws Exception;
    }

    public static final class Result {
        public boolean ok;
        public String message = "";
        public int videoFrames;
        public int audioFrames;
        public boolean hasAudio;
        public long durationMs;
        public int width, height;
    }

    private static final int[] AAC_RATES = {
            96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350
    };
    private static final int[] FLV_RATES = {5500, 11025, 22050, 44100};

    private FlvRemuxer() {}

    public static Result convert(Source src, OutputStream out, long wallMs) throws Exception {
        FirstPass fp = new FirstPass();
        fp.wallMs = wallMs;
        walk(src, fp);
        fp.rescaleToWall();

        Result r = new Result();
        r.width = fp.width;
        r.height = fp.height;
        r.videoFrames = fp.videoCount;
        r.audioFrames = fp.audioCount;
        r.hasAudio = fp.asc != null && fp.audioCount > 0;

        if (fp.avcC == null || fp.videoCount == 0) {
            r.ok = false;
            r.message = fp.unsupportedCodec
                    ? "该流不是 H.264（如 H.265/AV1），已保留原始文件"
                    : "缺少 H.264 序列头或视频帧，已保留原始文件";
            return r;
        }

        Mp4Muxer mux = new Mp4Muxer();
        mux.setVideo(fp.avcC, fp.width > 0 ? fp.width : 1920, fp.height > 0 ? fp.height : 1080);
        if (r.hasAudio) mux.setAudio(fp.asc, fp.sampleRate, fp.channels);

        // 按原始交错顺序喂给 muxer，保证 mdat 与 co64 一致
        for (Ev e : fp.events) {
            if (e.video) mux.addVideo(e.size, e.ptsMs, e.sync, e.ctsMs);
            else mux.addAudio(e.size, e.ptsMs * fp.sampleRate / 1000L);
        }

        final SecondPass sp = new SecondPass(src);
        mux.writeTo(out, new Mp4Muxer.PayloadWriter() {
            @Override public void write(OutputStream o) throws IOException {
                sp.out = o;
                try { walk(sp.src, sp); }
                catch (IOException e) { throw e; }
                catch (Exception e) { throw new IOException(e.getMessage()); }
            }
        });
        // walk 需要 Source，这里用包装方式传入
        r.durationMs = fp.durationMs();
        r.ok = true;
        r.message = r.hasAudio ? "已生成 MP4（H.264 + AAC）" : "已生成 MP4（仅视频轨）";
        return r;
    }

    /** 第二遍：严格镜像第一遍的过滤条件，把 sample 原始字节写进 mdat。 */
    private static final class SecondPass implements Visitor {
        OutputStream out;
        final Source src;
        boolean videoReady, audioReady;
        SecondPass(Source src) { this.src = src; }
        @Override public boolean readyVideo() { return videoReady; }
        @Override public boolean readyAudio() { return audioReady; }
        @Override public void onVideoConfig(byte[] cfg) { videoReady = true; }
        @Override public void onAudioConfig(byte[] cfg, int rateBits) { audioReady = true; }
        @Override public void onVideoSample(byte[] payload, long ts, boolean sync, int ctsMs) throws IOException {
            if (out != null) out.write(payload);
        }
        @Override public void onAudioSample(byte[] payload, long ts) throws IOException {
            if (out != null) out.write(payload);
        }
        @Override public void onUnsupported() {}
    }

    /* ---------------- 事件 / 第一遍 ---------------- */

    private static final class Ev {
        boolean video;
        int size;
        long ptsMs;      // DTS
        long ctsMs;      // PTS - DTS（B 帧）
        boolean sync;
        Ev(boolean v, int s, long p, boolean k) { video = v; size = s; ptsMs = p; sync = k; }
    }

    private static final class FirstPass implements Visitor {
        final List<Ev> events = new ArrayList<Ev>();
        byte[] avcC = null, asc = null;
        int sampleRate = 48000, channels = 2;
        int width = 0, height = 0;
        int videoCount, audioCount;
        boolean unsupportedCodec = false;

        long baseV = -1, baseA = -1, lastV = -1, lastA = -1;
        long stepV = 40, stepA = 21;   // 时间戳回退时的最小步进（视频≈25fps，音频≈AAC 1024/48k）
        long wallMs = 0;               // 真实录制时长（墙钟），用于最终时长校准

        @Override public boolean readyVideo() { return avcC != null; }
        @Override public boolean readyAudio() { return asc != null; }

        @Override public void onVideoConfig(byte[] cfg) {
            avcC = cfg;
            int[] wh = spsSize(cfg);
            if (wh != null) { width = wh[0]; height = wh[1]; }
        }

        @Override public void onAudioConfig(byte[] cfg, int rateBits) {
            asc = cfg;
            int b0 = cfg[0] & 0xFF, b1 = cfg[1] & 0xFF;
            int idx = ((b0 & 0x07) << 1) | ((b1 & 0x80) >> 7);
            if (idx < AAC_RATES.length) sampleRate = AAC_RATES[idx];
            else if (idx == 15 && cfg.length >= 5) {
                sampleRate = ((b1 & 0x7F) << 17) | ((cfg[2] & 0xFF) << 9) | ((cfg[3] & 0xFF) << 1) | ((cfg[4] & 0x80) >> 7);
            } else sampleRate = FLV_RATES[rateBits & 3];
            int ch = (b1 >> 3) & 0x0F;
            if (ch > 0) channels = ch;
        }

        @Override public void onVideoSample(byte[] payload, long ts, boolean sync, int ctsMs) {
            long t = normVideo(ts);
            Ev e = new Ev(true, payload.length, t, sync);
            e.ctsMs = ctsMs;
            events.add(e);
            videoCount++;
        }

        @Override public void onAudioSample(byte[] payload, long ts) {
            long t = normAudio(ts);
            events.add(new Ev(false, payload.length, t, false));
            audioCount++;
        }

        @Override public void onUnsupported() { unsupportedCodec = true; }

        // 保留真实间隔（含 >3s 的直播空隙），仅时间戳回退/停滞时按步进外推，保证单调。
        // 旧逻辑把 >3s 间隔压成 40ms，会抹掉直播里真实存在的长时间空隙，导致 MP4 时长缩水。
        private long normVideo(long ts) {
            if (baseV < 0) baseV = ts;
            long t = ts - baseV;
            if (t < 0) t = 0;
            if (lastV >= 0 && t <= lastV) t = lastV + stepV;
            lastV = t;
            return t;
        }

        private long normAudio(long ts) {
            if (baseA < 0) baseA = ts;
            long t = ts - baseA;
            if (t < 0) t = 0;
            if (lastA >= 0 && t <= lastA) t = lastA + stepA;
            lastA = t;
            return t;
        }

        // 把时间轴线性缩放到真实录制时长；差异 ≤5% 或比例异常时不缩放。
        void rescaleToWall() {
            if (wallMs <= 0 || events.isEmpty()) return;
            long raw = durationMs();
            if (raw <= 0) return;
            long diff = Math.abs(raw - wallMs);
            if (diff * 20 <= wallMs) return;
            double scale = (double) wallMs / (double) raw;
            if (scale < 0.5 || scale > 3.0) return;
            for (Ev e : events) {
                e.ptsMs = (long) (e.ptsMs * scale);
                e.ctsMs = (long) (e.ctsMs * scale);
            }
        }

        long durationMs() {
            long d = 0;
            for (Ev e : events) if (e.ptsMs + e.ctsMs > d) d = e.ptsMs + e.ctsMs;
            return d;
        }
    }

    /* ---------------- FLV 遍历 ---------------- */

    private interface Visitor {
        boolean readyVideo();       // 序列头是否已就绪（两遍共用同一判断，保证顺序一致）
        boolean readyAudio();
        void onVideoConfig(byte[] cfg);
        void onAudioConfig(byte[] cfg, int rateBits);
        void onVideoSample(byte[] payload, long ts, boolean sync, int ctsMs) throws IOException;
        void onAudioSample(byte[] payload, long ts) throws IOException;
        void onUnsupported();
    }

    private static void walk(Source src, Visitor v) throws Exception {
        InputStream in = src.open();
        try {
            byte[] h = new byte[9];
            if (!readFully(in, h, 9) || h[0] != 'F' || h[1] != 'L' || h[2] != 'V') {
                throw new IOException("源文件不是 FLV");
            }
            int headerSize = ((h[5] & 0xFF) << 24) | ((h[6] & 0xFF) << 16)
                    | ((h[7] & 0xFF) << 8) | (h[8] & 0xFF);
            if (headerSize > 9 && headerSize < 1024) skipFully(in, headerSize - 9);

            byte[] prev = new byte[4];
            byte[] th = new byte[11];
            while (true) {
                if (!readFully(in, prev, 4)) break;
                if (!readFully(in, th, 11)) break;
                int type = th[0] & 0xFF;
                int size = ((th[1] & 0xFF) << 16) | ((th[2] & 0xFF) << 8) | (th[3] & 0xFF);
                long ts = ((long) (th[7] & 0xFF) << 24) | ((long) (th[4] & 0xFF) << 16)
                        | ((long) (th[5] & 0xFF) << 8) | (th[6] & 0xFF);
                if (size <= 0 || size > 20 * 1024 * 1024) break;
                byte[] data = new byte[size];
                if (!readFully(in, data, size)) break;
                if (type == 9) parseVideo(data, ts, v);
                else if (type == 8) parseAudio(data, ts, v);
            }
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static void parseVideo(byte[] d, long ts, Visitor v) throws IOException {
        if (d.length < 2) return;
        int frameType = (d[0] >> 4) & 0x0F;
        int codec = d[0] & 0x0F;
        if (codec != 7) { v.onUnsupported(); return; }   // 7 = AVC；其余（HEVC / AV1）不转换
        int packetType = d[1] & 0xFF;
        if (packetType == 0) {
            if (d.length > 5) v.onVideoConfig(Arrays.copyOfRange(d, 5, d.length));
            return;
        }
        if (packetType != 1 || d.length <= 5 || !v.readyVideo()) return;
        // FLV AVC 的 3 字节 composition time offset（有符号 24 位），B 帧时非 0
        int cts = ((d[2] & 0xFF) << 16) | ((d[3] & 0xFF) << 8) | (d[4] & 0xFF);
        if (cts >= 0x800000) cts -= 0x1000000;
        v.onVideoSample(Arrays.copyOfRange(d, 5, d.length), ts, frameType == 1, cts);
    }

    private static void parseAudio(byte[] d, long ts, Visitor v) throws IOException {
        if (d.length < 2) return;
        int format = (d[0] >> 4) & 0x0F;
        if (format != 10) return;                       // 10 = AAC
        int rateBits = (d[0] >> 2) & 0x03;
        int packetType = d[1] & 0xFF;
        if (packetType == 0) {
            if (d.length > 3) v.onAudioConfig(Arrays.copyOfRange(d, 2, d.length), rateBits);
            return;
        }
        if (packetType != 1 || d.length <= 2 || !v.readyAudio()) return;
        v.onAudioSample(Arrays.copyOfRange(d, 2, d.length), ts);
    }

    /* ---------------- 从 avcC 里的 SPS 解析真实分辨率 ---------------- */

    static int[] spsSize(byte[] avcC) {
        try {
            if (avcC.length < 7) return null;
            int numSps = avcC[5] & 0x1F;
            if (numSps == 0 || avcC.length < 8) return null;
            int len = ((avcC[6] & 0xFF) << 8) | (avcC[7] & 0xFF);
            if (len <= 0 || 8 + len > avcC.length) return null;
            byte[] sps = Arrays.copyOfRange(avcC, 8, 8 + len);
            // 去掉 emulation prevention bytes
            byte[] rbsp = new byte[sps.length];
            int n = 0;
            for (int i = 1; i < sps.length; i++) {
                if (i + 2 < sps.length && sps[i] == 0 && sps[i + 1] == 0 && sps[i + 2] == 3) {
                    rbsp[n++] = 0; rbsp[n++] = 0; i += 2;
                } else rbsp[n++] = sps[i];
            }
            BR br = new BR(rbsp, n);
            int profile = br.u(8);
            br.u(8); br.u(8);            // constraints + level
            br.ue();                      // seq_parameter_set_id
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244
                    || profile == 44 || profile == 83 || profile == 86 || profile == 118
                    || profile == 128 || profile == 138 || profile == 139
                    || profile == 134 || profile == 135) {
                int chroma = br.ue();
                if (chroma == 3) br.u(1);
                br.ue(); br.ue(); br.u(1);
                if (br.u(1) != 0) {       // seq_scaling_matrix_present
                    int cnt = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < cnt; i++) {
                        if (br.u(1) != 0) {
                            int sz = i < 6 ? 16 : 64;
                            int last = 8, next = 8;
                            for (int j = 0; j < sz; j++) {
                                if (next != 0) { next = (last + br.se() + 256) % 256; }
                                last = next == 0 ? last : next;
                            }
                        }
                    }
                }
            }
            br.ue();                      // log2_max_frame_num_minus4
            int poc = br.ue();
            if (poc == 0) br.ue();
            else if (poc == 1) {
                br.u(1); br.se(); br.se();
                int k = br.ue();
                for (int i = 0; i < k && i < 64; i++) br.se();
            }
            br.ue();                      // max_num_ref_frames
            br.u(1);                      // gaps_in_frame_num
            int wMbs = br.ue() + 1;
            int hMap = br.ue() + 1;
            int frameMbsOnly = br.u(1);
            if (frameMbsOnly == 0) br.u(1);
            br.u(1);                      // direct_8x8_inference
            int cl = 0, cr = 0, ct = 0, cb = 0;
            if (br.u(1) != 0) { cl = br.ue(); cr = br.ue(); ct = br.ue(); cb = br.ue(); }
            int w = wMbs * 16 - (cl + cr) * 2;
            int h = (2 - frameMbsOnly) * hMap * 16 - (ct + cb) * 2 * (2 - frameMbsOnly);
            if (w > 0 && h > 0) return new int[]{w, h};
        } catch (Exception ignored) {}
        return null;
    }

    private static final class BR {
        private final byte[] d;
        private final int len;
        private int bit;
        BR(byte[] d, int len) { this.d = d; this.len = len; }
        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int idx = bit >> 3;
                int b = idx < len ? (d[idx] & 0xFF) : 0;
                v = (v << 1) | ((b >> (7 - (bit & 7))) & 1);
                bit++;
            }
            return v;
        }
        int ue() {
            int z = 0;
            while (z < 32 && u(1) == 0) z++;
            if (z == 0) return 0;
            return (int) ((z >= 31 ? 0x7FFFFFFFL : (1L << z)) - 1 + u(z));
        }
        int se() { int k = ue(); return (k + 1) / 2 * ((k & 1) == 1 ? 1 : -1); }
    }

    /* ---------------- IO 工具 ---------------- */

    private static boolean readFully(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static void skipFully(InputStream in, int n) throws IOException {
        byte[] tmp = new byte[Math.min(n, 512)];
        int left = n;
        while (left > 0) {
            int k = in.read(tmp, 0, Math.min(left, tmp.length));
            if (k < 0) return;
            left -= k;
        }
    }
}
