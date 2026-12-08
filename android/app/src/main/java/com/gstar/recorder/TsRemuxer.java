package com.gstar.recorder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MPEG-TS → MP4 无损封装转换（remux），用于 HLS(m3u8) 录下来的 .ts 文件。
 *
 * 同样不重编码：把 TS 里 Annex-B 的 H.264 NALU 转成 MP4 的 AVCC（长度前缀）格式，
 * 把 ADTS 帧去掉 7/9 字节头变成裸 AAC，然后交给 Mp4Muxer 打包。
 * 解析 PAT/PMT 找音视频 PID，重组 PES 并从 PES 头取 PTS。
 *
 * 遇到非 H.264（H.265 / fMP4 分片）时明确失败，调用方保留原始 .ts，绝不产出坏 MP4。
 */
public final class TsRemuxer {

    private static final int[] AAC_RATES = {
            96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350
    };

    private TsRemuxer() {}

    public static FlvRemuxer.Result convert(FlvRemuxer.Source src, OutputStream out, long wallMs) throws Exception {
        FirstPass fp = new FirstPass();
        fp.wallMs = wallMs;
        walk(src, fp);
        fp.rescaleToWall();

        FlvRemuxer.Result r = new FlvRemuxer.Result();
        r.videoFrames = fp.videoCount;
        r.audioFrames = fp.audioCount;
        r.hasAudio = fp.asc != null && fp.audioCount > 0;
        r.width = fp.width; r.height = fp.height;
        r.durationMs = fp.durationMs();

        if (fp.avcC == null || fp.videoCount == 0) {
            r.ok = false;
            r.message = fp.unsupported
                    ? "HLS 流不是 H.264（如 H.265 / fMP4），已保留原始文件"
                    : "TS 里缺少 H.264 序列参数，已保留原始文件";
            return r;
        }

        Mp4Muxer mux = new Mp4Muxer();
        mux.setVideo(fp.avcC, fp.width > 0 ? fp.width : 1920, fp.height > 0 ? fp.height : 1080);
        if (r.hasAudio) mux.setAudio(fp.asc, fp.sampleRate, fp.channels);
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

        r.ok = true;
        r.message = r.hasAudio ? "已生成 MP4（H.264 + AAC）" : "已生成 MP4（仅视频轨）";
        return r;
    }

    /* ---------------- 事件与两遍 Visitor ---------------- */

    private static final class Ev {
        boolean video; int size; long ptsMs; long ctsMs; boolean sync;
        Ev(boolean v, int s, long p, boolean k) { video = v; size = s; ptsMs = p; sync = k; }
    }

    private interface Visitor {
        boolean readyVideo();
        boolean readyAudio();
        void onVideoConfig(byte[] avcC, int w, int h);
        void onAudioConfig(byte[] asc, int rate, int ch);
        void onVideoSample(byte[] avcc, long dtsMs, boolean sync, int ctsMs) throws IOException;
        void onAudioSample(byte[] raw, long ptsMs) throws IOException;
        void onUnsupported();
    }

    private static final class FirstPass implements Visitor {
        final List<Ev> events = new ArrayList<Ev>();
        byte[] avcC, asc;
        int sampleRate = 48000, channels = 2, width, height;
        int videoCount, audioCount;
        boolean unsupported;
        long baseV = -1, baseA = -1, lastV = -1, lastA = -1;
        long stepV = 40, stepA = 21;
        long wallMs = 0;

        public boolean readyVideo() { return avcC != null; }
        public boolean readyAudio() { return asc != null; }
        public void onVideoConfig(byte[] c, int w, int h) { avcC = c; width = w; height = h; }
        public void onAudioConfig(byte[] c, int rate, int ch) { asc = c; sampleRate = rate; channels = ch; }
        public void onUnsupported() { unsupported = true; }

        public void onVideoSample(byte[] avcc, long dtsMs, boolean sync, int ctsMs) {
            long t = normVideo(dtsMs);
            Ev e = new Ev(true, avcc.length, t, sync);
            e.ctsMs = ctsMs;
            events.add(e);
            videoCount++;
        }

        public void onAudioSample(byte[] raw, long ptsMs) {
            long t = normAudio(ptsMs);
            events.add(new Ev(false, raw.length, t, false));
            audioCount++;
        }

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

    private static final class SecondPass implements Visitor {
        OutputStream out;
        final FlvRemuxer.Source src;
        boolean vReady, aReady;
        SecondPass(FlvRemuxer.Source s) { src = s; }
        public boolean readyVideo() { return vReady; }
        public boolean readyAudio() { return aReady; }
        public void onVideoConfig(byte[] c, int w, int h) { vReady = true; }
        public void onAudioConfig(byte[] c, int rate, int ch) { aReady = true; }
        public void onUnsupported() {}
        public void onVideoSample(byte[] p, long dts, boolean sync, int ctsMs) throws IOException {
            if (out != null) out.write(p);
        }
        public void onAudioSample(byte[] p, long pts) throws IOException {
            if (out != null) out.write(p);
        }
    }

    /* ---------------- TS 遍历 ---------------- */

    private static void walk(FlvRemuxer.Source src, Visitor v) throws Exception {
        InputStream in = src.open();
        try {
            int pmtPid = -1;
            int videoPid = -1, audioPid = -1;
            int videoType = 0, audioType = 0;
            Map<Integer, ByteArrayOutputStream> pes = new HashMap<Integer, ByteArrayOutputStream>();
            byte[] pkt = new byte[188];

            while (readFully(in, pkt, 188)) {
                if ((pkt[0] & 0xFF) != 0x47) continue;
                int pid = ((pkt[1] & 0x1F) << 8) | (pkt[2] & 0xFF);
                boolean pusi = (pkt[1] & 0x40) != 0;
                int afc = (pkt[3] >> 4) & 0x03;
                if (afc == 0 || afc == 2) continue;
                int off = 4;
                if (afc == 3) {
                    int alen = pkt[4] & 0xFF;
                    off = 5 + alen;
                    if (off > 188) continue;
                }
                if (off >= 188) continue;
                int plen = 188 - off;
                byte[] payload = new byte[plen];
                System.arraycopy(pkt, off, payload, 0, plen);

                if (pid == 0 && pusi) {
                    int p = parsePat(payload);
                    if (p > 0) pmtPid = p;
                    continue;
                }
                if (pmtPid > 0 && pid == pmtPid && pusi) {
                    int[] types = parsePmt(payload);
                    if (types != null) {
                        videoPid = types[0]; audioPid = types[1];
                        videoType = types[2]; audioType = types[3];
                        if (videoPid > 0 && videoType != 0x1B) v.onUnsupported();   // 0x1B = H.264
                    }
                    continue;
                }
                if (videoPid < 0) continue;
                if (pid != videoPid && pid != audioPid) continue;

                if (pusi) {
                    ByteArrayOutputStream old = pes.get(pid);
                    if (old != null && old.size() > 0) {
                        handlePes(old.toByteArray(), pid == videoPid, videoType, audioType, v);
                    }
                    pes.put(pid, new ByteArrayOutputStream());
                }
                ByteArrayOutputStream buf = pes.get(pid);
                if (buf == null) { buf = new ByteArrayOutputStream(); pes.put(pid, buf); }
                buf.write(payload, 0, plen);
            }

            // 收尾
            for (Map.Entry<Integer, ByteArrayOutputStream> e : pes.entrySet()) {
                byte[] b = e.getValue().toByteArray();
                if (b.length > 0) {
                    handlePes(b, e.getKey() == videoPid, videoType, audioType, v);
                }
            }
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static void handlePes(byte[] p, boolean isVideo, int videoType, int audioType,
                                  Visitor v) throws IOException {
        if (p.length < 9 || p[0] != 0 || p[1] != 0 || p[2] != 1) return;
        long ptsMs = -1, dtsMs = -1;
        int pflags = p[7] & 0xC0;
        if (pflags == 0x80 && p.length >= 14) {          // 只有 PTS
            ptsMs = readPts(p, 9) / 90L;
            dtsMs = ptsMs;
        } else if (pflags == 0xC0 && p.length >= 19) {   // PTS + DTS（有 B 帧）
            ptsMs = readPts(p, 9) / 90L;
            dtsMs = readPts(p, 14) / 90L;
        }
        long sampleDts = dtsMs >= 0 ? dtsMs : (ptsMs >= 0 ? ptsMs : 0);
        int ctsMs = (int) ((ptsMs >= 0 && dtsMs >= 0) ? ptsMs - dtsMs : 0);
        int headerLen = 9 + (p[8] & 0xFF);
        if (headerLen >= p.length) return;
        byte[] data = new byte[p.length - headerLen];
        System.arraycopy(p, headerLen, data, 0, data.length);

        if (isVideo) {
            if (videoType != 0x1B) { v.onUnsupported(); return; }
            byte[][] nals = splitAnnexB(data);
            if (nals.length == 0) return;
            ByteArrayOutputStream avcc = new ByteArrayOutputStream();
            byte[] sps = null, pps = null;
            boolean sync = false;
            for (byte[] nal : nals) {
                int t = nal[0] & 0x1F;
                if (t == 7) sps = nal;
                else if (t == 8) pps = nal;
                else if (t == 5) sync = true;
                if (t == 7 || t == 8) continue;   // 参数集不放进 sample
                avcc.write((nal.length >>> 24) & 0xFF);
                avcc.write((nal.length >>> 16) & 0xFF);
                avcc.write((nal.length >>> 8) & 0xFF);
                avcc.write(nal.length & 0xFF);
                avcc.write(nal, 0, nal.length);
            }
            if (sps != null && pps != null && !v.readyVideo()) {
                byte[] cfg = buildAvcC(sps, pps);
                int[] wh = FlvRemuxer.spsSize(cfg);
                v.onVideoConfig(cfg, wh == null ? 0 : wh[0], wh == null ? 0 : wh[1]);
            }
            if (!v.readyVideo() || avcc.size() == 0) return;
            v.onVideoSample(avcc.toByteArray(), sampleDts, sync, ctsMs);
        } else {
            if (audioPidUnused(audioType)) return;
            int pos = 0;
            while (pos + 7 <= data.length) {
                if ((data[pos] & 0xFF) != 0xFF || (data[pos + 1] & 0xF0) != 0xF0) break;
                int frameLen = ((data[pos + 3] & 0x03) << 11)
                        | ((data[pos + 4] & 0xFF) << 3)
                        | ((data[pos + 5] & 0xFF) >> 5);
                // protection_absent = 1 → 无 CRC，头长 7；= 0 → 有 CRC，头长 9
                int head = (data[pos + 1] & 0x01) == 1 ? 7 : 9;
                if (frameLen < head || pos + frameLen > data.length) break;
                int profile = (data[pos + 2] >> 6) & 0x03;   // 0=Main 1=LC 2=SSR 3=LTP
                int freqIdx = (data[pos + 2] >> 2) & 0x0F;
                int ch = ((data[pos + 2] & 0x01) << 2) | ((data[pos + 3] >> 6) & 0x03);
                if (!v.readyAudio() && freqIdx < AAC_RATES.length && ch > 0) {
                    v.onAudioConfig(buildAsc(profile + 1, freqIdx, ch), AAC_RATES[freqIdx], ch);
                }
                if (!v.readyAudio()) break;
                byte[] raw = new byte[frameLen - head];
                System.arraycopy(data, pos + head, raw, 0, raw.length);
                v.onAudioSample(raw, ptsMs >= 0 ? ptsMs : 0);
                pos += frameLen;
            }
        }
    }

    private static boolean audioPidUnused(int t) { return t != 0x0F && t != 0x11; }

    /** 从 PES 头读 33 位 PTS/DTS（90kHz）。 */
    private static long readPts(byte[] p, int o) {
        return ((long) (p[o] & 0x0E) >> 1) << 30
                | (long) (p[o + 1] & 0xFF) << 22
                | (long) ((p[o + 2] & 0xFE) >> 1) << 15
                | (long) (p[o + 3] & 0xFF) << 7
                | (long) ((p[o + 4] & 0xFE) >> 1);
    }

    /* ---------------- Annex-B / avcC / ASC ---------------- */

    private static byte[][] splitAnnexB(byte[] d) {
        List<byte[]> out = new ArrayList<byte[]>();
        int start = -1;
        for (int i = 0; i + 2 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                if (start >= 0) {
                    int end = i;
                    while (end > start && d[end - 1] == 0) end--;   // 兼容 4 字节起始码
                    if (end > start) out.add(java.util.Arrays.copyOfRange(d, start, end));
                }
                i += 2;
                start = i + 1;
            }
        }
        if (start >= 0 && start < d.length) out.add(java.util.Arrays.copyOfRange(d, start, d.length));
        return out.toArray(new byte[out.size()][]);
    }

    private static byte[] buildAvcC(byte[] sps, byte[] pps) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1);
        b.write(sps.length > 1 ? sps[1] & 0xFF : 0x64);
        b.write(sps.length > 2 ? sps[2] & 0xFF : 0);
        b.write(sps.length > 3 ? sps[3] & 0xFF : 0x1F);
        b.write(0xFF);       // lengthSizeMinusOne = 3 (4 字节长度)
        b.write(0xE1);       // 1 个 SPS
        b.write((sps.length >>> 8) & 0xFF); b.write(sps.length & 0xFF);
        b.write(sps, 0, sps.length);
        b.write(1);          // 1 个 PPS
        b.write((pps.length >>> 8) & 0xFF); b.write(pps.length & 0xFF);
        b.write(pps, 0, pps.length);
        return b.toByteArray();
    }

    private static byte[] buildAsc(int objType, int freqIdx, int ch) {
        return new byte[]{
                (byte) ((objType << 3) | ((freqIdx >> 1) & 0x07)),
                (byte) (((freqIdx & 1) << 7) | (ch << 3))
        };
    }

    /* ---------------- PAT / PMT ---------------- */

    private static int parsePat(byte[] payload) {
        if (payload.length < 12) return -1;
        int ptr = payload[0] & 0xFF;
        int s = 1 + ptr;
        if (s + 11 > payload.length) return -1;
        if ((payload[s] & 0xFF) != 0x00) return -1;
        int prog = ((payload[s + 8] & 0xFF) << 8) | (payload[s + 9] & 0xFF);
        int pid = ((payload[s + 10] & 0x1F) << 8) | (payload[s + 11] & 0xFF);
        return prog != 0 && pid > 0 ? pid : -1;
    }

    /** 返回 {videoPid, audioPid, videoType, audioType}。 */
    private static int[] parsePmt(byte[] payload) {
        if (payload.length < 16) return null;
        int ptr = payload[0] & 0xFF;
        int s = 1 + ptr;
        if (s + 12 > payload.length) return null;
        if ((payload[s] & 0xFF) != 0x02) return null;
        int secLen = ((payload[s + 1] & 0x0F) << 8) | (payload[s + 2] & 0xFF);
        int end = Math.min(s + 3 + secLen - 4, payload.length);
        int infoLen = ((payload[s + 10] & 0x0F) << 8) | (payload[s + 11] & 0xFF);
        int pos = s + 12 + infoLen;
        int vPid = -1, aPid = -1, vType = 0, aType = 0;
        while (pos + 5 <= end) {
            int type = payload[pos] & 0xFF;
            int pid = ((payload[pos + 1] & 0x1F) << 8) | (payload[pos + 2] & 0xFF);
            int esLen = ((payload[pos + 3] & 0x0F) << 8) | (payload[pos + 4] & 0xFF);
            if (type == 0x1B || type == 0x24) { vPid = pid; vType = type; }
            else if (type == 0x0F || type == 0x11) { aPid = pid; aType = type; }
            pos += 5 + esLen;
        }
        return new int[]{vPid, aPid, vType, aType};
    }

    private static boolean readFully(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }
}
