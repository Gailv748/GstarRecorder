package main

import (
	"bufio"
	"bytes"
	"errors"
	"io"
	"os"
)

// 无损转封装：FLV / MPEG-TS → MP4。不解码、不重编码，码流逐字节原样保留。
// 两遍扫描：第一遍收集 sample 元数据，第二遍流式写 mdat，不需要可 seek 的输出流。

type remuxSource interface {
	Open() (io.ReadCloser, error)
}

type fileSource struct{ path string }

func (f fileSource) Open() (io.ReadCloser, error) {
	fh, err := os.Open(f.path)
	if err != nil {
		return nil, err
	}
	return bufReadCloser{bufio.NewReaderSize(fh, 256*1024), fh}, nil
}

type bufReadCloser struct {
	*bufio.Reader
	c io.Closer
}

func (b bufReadCloser) Close() error { return b.c.Close() }

type RemuxResult struct {
	OK          bool   `json:"ok"`
	Message     string `json:"message"`
	VideoFrames int    `json:"videoFrames"`
	AudioFrames int    `json:"audioFrames"`
	HasAudio    bool   `json:"hasAudio"`
	DurationMs  int64  `json:"durationMs"`
	Width       int    `json:"width"`
	Height      int    `json:"height"`
}

type remuxEvent struct {
	video bool
	size  int
	dts   int64 // 统一为毫秒，喂 muxer 时音频再换算
	cts   int64
	sync  bool
}

type remuxFirst struct {
	events                 []remuxEvent
	avcC, asc              []byte
	sampleRate, channels   int
	width, height          int
	videoCount, audioCount int
	unsupported            bool
	baseV, baseA           int64 // 音视频各自的时间戳基准（直播流两者基准未必一致）
	lastV, lastA           int64
	stepV, stepA           int64 // 时间戳回退时的最小步进（视频≈25fps，音频≈AAC 1024/48k）
	wallMs                 int64 // 真实录制时长（墙钟），用于最终时长校准
}

func newFirst() *remuxFirst {
	return &remuxFirst{
		sampleRate: 48000, channels: 2,
		baseV: -1, baseA: -1, lastV: -1, lastA: -1,
		stepV: 40, stepA: 21,
	}
}

// normVideo 规范化视频时间戳：保留真实间隔（含 >3s 的直播空隙）；
// 仅当时间戳回退或停滞时按 stepV 外推，保证单调递增。
// 旧实现把 >3s 的间隔压成 40ms，会把直播里真实存在的长时间空隙抹掉，导致 MP4 时长严重缩水。
func (f *remuxFirst) normVideo(ts int64) int64 {
	if f.baseV < 0 {
		f.baseV = ts
	}
	x := ts - f.baseV
	if x < 0 {
		x = 0
	}
	if f.lastV >= 0 && x <= f.lastV {
		x = f.lastV + f.stepV
	}
	f.lastV = x
	return x
}

func (f *remuxFirst) normAudio(ts int64) int64 {
	if f.baseA < 0 {
		f.baseA = ts
	}
	x := ts - f.baseA
	if x < 0 {
		x = 0
	}
	if f.lastA >= 0 && x <= f.lastA {
		x = f.lastA + f.stepA
	}
	f.lastA = x
	return x
}

func (f *remuxFirst) onVideoSample(p []byte, ts int64, sync bool, cts int64) {
	t := f.normVideo(ts)
	f.events = append(f.events, remuxEvent{true, len(p), t, cts, sync})
	f.videoCount++
}

func (f *remuxFirst) onAudioSample(p []byte, ts int64) {
	t := f.normAudio(ts)
	f.events = append(f.events, remuxEvent{false, len(p), t, 0, false})
	f.audioCount++
}

// rescaleToWall 把时间轴线性缩放到真实录制时长。
// 直播流时间戳常不连续（断流重连、CDN 切换、时间戳回退），即便保留真实间隔，
// 总时长仍可能偏离墙钟。用真实录制时长校准，保证「录多久就是多久」，
// 音视频同比例缩放不会失步。差异 ≤5% 时视为流时间戳可靠，不缩放。
func (f *remuxFirst) rescaleToWall() {
	if f.wallMs <= 0 || len(f.events) == 0 {
		return
	}
	raw := f.durationMs()
	if raw <= 0 {
		return
	}
	diff := raw - f.wallMs
	if diff < 0 {
		diff = -diff
	}
	if diff*20 <= f.wallMs {
		return
	}
	scale := float64(f.wallMs) / float64(raw)
	// 保护：只在合理范围内校准，避免流时间戳单位异常/长时间断流空转导致病态拉伸或压缩
	if scale < 0.5 || scale > 3.0 {
		return
	}
	for i := range f.events {
		e := &f.events[i]
		e.dts = int64(float64(e.dts) * scale)
		e.cts = int64(float64(e.cts) * scale)
	}
}

func (f *remuxFirst) durationMs() int64 {
	var d int64
	for _, e := range f.events {
		if p := e.dts + e.cts; p > d {
			d = p
		}
	}
	return d
}

func (f *remuxFirst) result() RemuxResult {
	return RemuxResult{
		VideoFrames: f.videoCount, AudioFrames: f.audioCount,
		HasAudio:   f.asc != nil && f.audioCount > 0,
		DurationMs: f.durationMs(), Width: f.width, Height: f.height,
	}
}

// buildMux 把第一遍结果灌进 Mp4Muxer，返回供第二遍写 payload 的回调。
func (f *remuxFirst) buildMux() (*Mp4Muxer, error) {
	if f.avcC == nil || f.videoCount == 0 {
		return nil, errors.New("缺少 H.264 序列头或视频帧，已保留原始文件")
	}
	m := &Mp4Muxer{}
	w, h := f.width, f.height
	if w <= 0 {
		w = 1920
	}
	if h <= 0 {
		h = 1080
	}
	m.SetVideo(f.avcC, w, h)
	if f.asc != nil && f.audioCount > 0 {
		m.SetAudio(f.asc, f.sampleRate, f.channels)
	}
	for _, e := range f.events {
		if e.video {
			m.AddVideo(e.size, e.dts, e.sync, e.cts)
		} else {
			m.AddAudio(e.size, e.dts*int64(f.sampleRate)/1000)
		}
	}
	return m, nil
}

func finishResult(f *remuxFirst, msg string) RemuxResult {
	r := f.result()
	r.OK = true
	r.Message = msg
	return r
}

func readFully(r io.Reader, b []byte) bool {
	n, err := io.ReadFull(r, b)
	return n == len(b) && err == nil
}

func skipFully(r io.Reader, n int64) {
	_, _ = io.CopyN(io.Discard, r, n)
}

/* ==================== AAC 参数 ==================== */

var aacRates = []int{96000, 88200, 64000, 48000, 44100, 32000,
	24000, 22050, 16000, 12000, 11025, 8000, 7350}

func ascParams(cfg []byte, rateBits int, f *remuxFirst) {
	if len(cfg) < 2 {
		return
	}
	b0, b1 := int(cfg[0])&0xFF, int(cfg[1])&0xFF
	idx := ((b0 & 0x07) << 1) | ((b1 & 0x80) >> 7)
	if idx < len(aacRates) {
		f.sampleRate = aacRates[idx]
	} else if idx == 15 && len(cfg) >= 5 {
		f.sampleRate = ((b1 & 0x7F) << 17) | ((int(cfg[2]) & 0xFF) << 9) |
			((int(cfg[3]) & 0xFF) << 1) | ((int(cfg[4]) & 0x80) >> 7)
	} else {
		f.sampleRate = []int{5500, 11025, 22050, 44100}[rateBits&3]
	}
	if ch := (b1 >> 3) & 0x0F; ch > 0 {
		f.channels = ch
	}
}

/* ==================== FLV → MP4 ==================== */

type flvVisitor interface {
	ReadyVideo() bool
	ReadyAudio() bool
	OnVideoConfig(cfg []byte)
	OnAudioConfig(cfg []byte, rateBits int)
	OnVideoSample(p []byte, ts int64, sync bool, cts int64) error
	OnAudioSample(p []byte, ts int64) error
	OnUnsupported()
}

type flvFirst struct{ f *remuxFirst }

func (v *flvFirst) ReadyVideo() bool { return v.f.avcC != nil }
func (v *flvFirst) ReadyAudio() bool { return v.f.asc != nil }
func (v *flvFirst) OnVideoConfig(cfg []byte) {
	v.f.avcC = cfg
	if wh := spsSize(cfg); wh != nil {
		v.f.width, v.f.height = wh[0], wh[1]
	}
}
func (v *flvFirst) OnAudioConfig(cfg []byte, rateBits int) {
	v.f.asc = cfg
	ascParams(cfg, rateBits, v.f)
}
func (v *flvFirst) OnVideoSample(p []byte, ts int64, sync bool, cts int64) error {
	v.f.onVideoSample(p, ts, sync, cts)
	return nil
}
func (v *flvFirst) OnAudioSample(p []byte, ts int64) error {
	v.f.onAudioSample(p, ts)
	return nil
}
func (v *flvFirst) OnUnsupported() { v.f.unsupported = true }

type flvSecond struct {
	src            remuxSource
	out            io.Writer
	vReady, aReady bool
}

func (v *flvSecond) ReadyVideo() bool          { return v.vReady }
func (v *flvSecond) ReadyAudio() bool          { return v.aReady }
func (v *flvSecond) OnVideoConfig([]byte)      { v.vReady = true }
func (v *flvSecond) OnAudioConfig([]byte, int) { v.aReady = true }
func (v *flvSecond) OnVideoSample(p []byte, _ int64, _ bool, _ int64) error {
	_, err := v.out.Write(p)
	return err
}
func (v *flvSecond) OnAudioSample(p []byte, _ int64) error {
	_, err := v.out.Write(p)
	return err
}
func (v *flvSecond) OnUnsupported() {}

func walkFLV(src remuxSource, v flvVisitor) error {
	in, err := src.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	h := make([]byte, 9)
	if !readFully(in, h) || h[0] != 'F' || h[1] != 'L' || h[2] != 'V' {
		return errors.New("源文件不是 FLV")
	}
	headerSize := int64(uint32(h[5])<<24 | uint32(h[6])<<16 | uint32(h[7])<<8 | uint32(h[8]))
	if headerSize > 9 && headerSize < 1024 {
		skipFully(in, headerSize-9)
	}
	prev := make([]byte, 4)
	th := make([]byte, 11)
	for {
		if !readFully(in, prev) || !readFully(in, th) {
			break
		}
		typ := int(th[0]) & 0xFF
		size := int(th[1])<<16 | int(th[2])<<8 | int(th[3])
		ts := int64(th[7])<<24 | int64(th[4])<<16 | int64(th[5])<<8 | int64(th[6])
		if size <= 0 || size > 20*1024*1024 {
			break
		}
		data := make([]byte, size)
		if !readFully(in, data) {
			break
		}
		if typ == 9 {
			if err := parseFLVVideo(data, ts, v); err != nil {
				return err
			}
		} else if typ == 8 {
			if err := parseFLVAudio(data, ts, v); err != nil {
				return err
			}
		}
	}
	return nil
}

func parseFLVVideo(d []byte, ts int64, v flvVisitor) error {
	if len(d) < 2 {
		return nil
	}
	frameType := (d[0] >> 4) & 0x0F
	codec := d[0] & 0x0F
	if codec != 7 {
		v.OnUnsupported()
		return nil
	}
	packetType := int(d[1]) & 0xFF
	if packetType == 0 {
		if len(d) > 5 {
			v.OnVideoConfig(append([]byte(nil), d[5:]...))
		}
		return nil
	}
	if packetType != 1 || len(d) <= 5 || !v.ReadyVideo() {
		return nil
	}
	cts := int64(int(d[2])<<16 | int(d[3])<<8 | int(d[4]))
	if cts >= 0x800000 {
		cts -= 0x1000000
	}
	return v.OnVideoSample(d[5:], ts, frameType == 1, cts)
}

func parseFLVAudio(d []byte, ts int64, v flvVisitor) error {
	if len(d) < 2 {
		return nil
	}
	format := (d[0] >> 4) & 0x0F
	if format != 10 {
		return nil
	}
	rateBits := int((d[0] >> 2) & 0x03)
	packetType := int(d[1]) & 0xFF
	if packetType == 0 {
		if len(d) > 3 {
			v.OnAudioConfig(append([]byte(nil), d[2:]...), rateBits)
		}
		return nil
	}
	if packetType != 1 || len(d) <= 2 || !v.ReadyAudio() {
		return nil
	}
	return v.OnAudioSample(d[2:], ts)
}

// RemuxFLV 把 HTTP-FLV 录下来的 .flv 无损转成 MP4。
// wallMs 为真实录制时长（墙钟），用于校准时长；≤0 表示不校准。
func RemuxFLV(src remuxSource, out io.Writer, wallMs int64) (RemuxResult, error) {
	f := newFirst()
	f.wallMs = wallMs
	if err := walkFLV(src, &flvFirst{f}); err != nil {
		return RemuxResult{}, err
	}
	f.rescaleToWall()
	if f.avcC == nil || f.videoCount == 0 {
		r := f.result()
		if f.unsupported {
			r.Message = "该流不是 H.264（如 H.265/AV1），已保留原始文件"
		} else {
			r.Message = "缺少 H.264 序列头或视频帧，已保留原始文件"
		}
		return r, nil
	}
	m, err := f.buildMux()
	if err != nil {
		return f.result(), nil
	}
	sp := &flvSecond{src: src}
	err = m.WriteTo(out, func(w io.Writer) error {
		sp.out = w
		return walkFLV(sp.src, sp)
	})
	if err != nil {
		return RemuxResult{}, err
	}
	msg := "已生成 MP4（仅视频轨）"
	if f.asc != nil && f.audioCount > 0 {
		msg = "已生成 MP4（H.264 + AAC）"
	}
	return finishResult(f, msg), nil
}

/* ==================== MPEG-TS → MP4 ==================== */

type tsVisitor interface {
	ReadyVideo() bool
	ReadyAudio() bool
	OnVideoConfig(cfg []byte, w, h int)
	OnAudioConfig(asc []byte, rate, ch int)
	OnVideoSample(avcc []byte, dts int64, sync bool, cts int64) error
	OnAudioSample(raw []byte, pts int64) error
	OnUnsupported()
}

type tsFirst struct{ f *remuxFirst }

func (v *tsFirst) ReadyVideo() bool { return v.f.avcC != nil }
func (v *tsFirst) ReadyAudio() bool { return v.f.asc != nil }
func (v *tsFirst) OnVideoConfig(c []byte, w, h int) {
	v.f.avcC, v.f.width, v.f.height = c, w, h
}
func (v *tsFirst) OnAudioConfig(c []byte, rate, ch int) {
	v.f.asc, v.f.sampleRate, v.f.channels = c, rate, ch
}
func (v *tsFirst) OnVideoSample(p []byte, ts int64, sync bool, cts int64) error {
	v.f.onVideoSample(p, ts, sync, cts)
	return nil
}
func (v *tsFirst) OnAudioSample(p []byte, ts int64) error {
	v.f.onAudioSample(p, ts)
	return nil
}
func (v *tsFirst) OnUnsupported() { v.f.unsupported = true }

type tsSecond struct {
	src            remuxSource
	out            io.Writer
	vReady, aReady bool
}

func (v *tsSecond) ReadyVideo() bool               { return v.vReady }
func (v *tsSecond) ReadyAudio() bool               { return v.aReady }
func (v *tsSecond) OnVideoConfig([]byte, int, int) { v.vReady = true }
func (v *tsSecond) OnAudioConfig([]byte, int, int) { v.aReady = true }
func (v *tsSecond) OnVideoSample(p []byte, _ int64, _ bool, _ int64) error {
	_, err := v.out.Write(p)
	return err
}
func (v *tsSecond) OnAudioSample(p []byte, _ int64) error {
	_, err := v.out.Write(p)
	return err
}
func (v *tsSecond) OnUnsupported() {}

func walkTS(src remuxSource, v tsVisitor) error {
	in, err := src.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	pmtPid, videoPid, audioPid := -1, -1, -1
	videoType, audioType := 0, 0
	pes := make(map[int]*bytes.Buffer)
	pkt := make([]byte, 188)
	for readFully(in, pkt) {
		if pkt[0] != 0x47 {
			continue
		}
		pid := int(pkt[1]&0x1F)<<8 | int(pkt[2])
		pusi := pkt[1]&0x40 != 0
		afc := (pkt[3] >> 4) & 0x03
		if afc == 0 || afc == 2 {
			continue
		}
		off := 4
		if afc == 3 {
			off = 5 + int(pkt[4])
			if off > 188 {
				continue
			}
		}
		if off >= 188 {
			continue
		}
		payload := pkt[off:188]

		if pid == 0 && pusi {
			if p := parsePAT(payload); p > 0 {
				pmtPid = p
			}
			continue
		}
		if pmtPid > 0 && pid == pmtPid && pusi {
			if t := parsePMT(payload); t != nil {
				videoPid, audioPid = t[0], t[1]
				videoType, audioType = t[2], t[3]
				if videoPid > 0 && videoType != 0x1B {
					v.OnUnsupported()
				}
			}
			continue
		}
		if videoPid < 0 || (pid != videoPid && pid != audioPid) {
			continue
		}
		if pusi {
			if old := pes[pid]; old != nil && old.Len() > 0 {
				if err := handlePES(old.Bytes(), pid == videoPid, videoType, audioType, v); err != nil {
					return err
				}
			}
			pes[pid] = bytes.NewBuffer(nil)
		}
		buf := pes[pid]
		if buf == nil {
			buf = bytes.NewBuffer(nil)
			pes[pid] = buf
		}
		buf.Write(payload)
	}
	for pid, b := range pes {
		if b.Len() > 0 {
			if err := handlePES(b.Bytes(), pid == videoPid, videoType, audioType, v); err != nil {
				return err
			}
		}
	}
	return nil
}

func handlePES(p []byte, isVideo bool, videoType, audioType int, v tsVisitor) error {
	if len(p) < 9 || p[0] != 0 || p[1] != 0 || p[2] != 1 {
		return nil
	}
	ptsMs, dtsMs := int64(-1), int64(-1)
	switch p[7] & 0xC0 {
	case 0x80:
		if len(p) >= 14 {
			ptsMs = readPTS(p, 9) / 90
			dtsMs = ptsMs
		}
	case 0xC0:
		if len(p) >= 19 {
			ptsMs = readPTS(p, 9) / 90
			dtsMs = readPTS(p, 14) / 90
		}
	}
	sampleDts := dtsMs
	if sampleDts < 0 {
		sampleDts = ptsMs
	}
	if sampleDts < 0 {
		sampleDts = 0
	}
	var cts int64
	if ptsMs >= 0 && dtsMs >= 0 {
		cts = ptsMs - dtsMs
	}
	headerLen := 9 + int(p[8])
	if headerLen >= len(p) {
		return nil
	}
	data := p[headerLen:]

	if isVideo {
		if videoType != 0x1B {
			v.OnUnsupported()
			return nil
		}
		nals := splitAnnexB(data)
		if len(nals) == 0 {
			return nil
		}
		avcc := bytes.NewBuffer(nil)
		var sps, pps []byte
		sync := false
		for _, nal := range nals {
			t := nal[0] & 0x1F
			switch t {
			case 7:
				sps = nal
			case 8:
				pps = nal
			case 5:
				sync = true
			}
			if t == 7 || t == 8 {
				continue
			}
			n := len(nal)
			avcc.Write([]byte{byte(n >> 24), byte(n >> 16), byte(n >> 8), byte(n)})
			avcc.Write(nal)
		}
		if sps != nil && pps != nil && !v.ReadyVideo() {
			cfg := buildAvcC(sps, pps)
			w, h := 0, 0
			if wh := spsSize(cfg); wh != nil {
				w, h = wh[0], wh[1]
			}
			v.OnVideoConfig(cfg, w, h)
		}
		if !v.ReadyVideo() || avcc.Len() == 0 {
			return nil
		}
		return v.OnVideoSample(avcc.Bytes(), sampleDts, sync, cts)
	}
	if audioType != 0x0F && audioType != 0x11 {
		return nil
	}
	pos := 0
	for pos+7 <= len(data) {
		d := data[pos:]
		if d[0] != 0xFF || d[1]&0xF0 != 0xF0 {
			break
		}
		frameLen := int(d[3]&0x03)<<11 | int(d[4])<<3 | int(d[5])>>5
		head := 9
		if d[1]&0x01 == 1 {
			head = 7 // protection_absent = 1 → 无 CRC
		}
		if frameLen < head || pos+frameLen > len(data) {
			break
		}
		profile := int((d[2] >> 6) & 0x03)
		freqIdx := int((d[2] >> 2) & 0x0F)
		ch := int(d[2]&0x01)<<2 | int((d[3]>>6)&0x03)
		if !v.ReadyAudio() && freqIdx < len(aacRates) && ch > 0 {
			v.OnAudioConfig(buildASC(profile+1, freqIdx, ch), aacRates[freqIdx], ch)
		}
		if !v.ReadyAudio() {
			break
		}
		pts := ptsMs
		if pts < 0 {
			pts = 0
		}
		if err := v.OnAudioSample(d[head:frameLen], pts); err != nil {
			return err
		}
		pos += frameLen
	}
	return nil
}

func readPTS(p []byte, o int) int64 {
	return int64(p[o]&0x0E)>>1<<30 |
		int64(p[o+1])<<22 |
		int64(p[o+2]&0xFE)>>1<<15 |
		int64(p[o+3])<<7 |
		int64(p[o+4]&0xFE)>>1
}

func splitAnnexB(d []byte) [][]byte {
	var out [][]byte
	start := -1
	for i := 0; i+2 < len(d); i++ {
		if d[i] == 0 && d[i+1] == 0 && d[i+2] == 1 {
			if start >= 0 {
				end := i
				for end > start && d[end-1] == 0 {
					end--
				}
				if end > start {
					out = append(out, d[start:end])
				}
			}
			i += 2
			start = i + 1
		}
	}
	if start >= 0 && start < len(d) {
		out = append(out, d[start:])
	}
	return out
}

func buildAvcC(sps, pps []byte) []byte {
	b := bytes.NewBuffer(nil)
	b.WriteByte(1)
	if len(sps) > 1 {
		b.WriteByte(sps[1])
	} else {
		b.WriteByte(0x64)
	}
	if len(sps) > 2 {
		b.WriteByte(sps[2])
	} else {
		b.WriteByte(0)
	}
	if len(sps) > 3 {
		b.WriteByte(sps[3])
	} else {
		b.WriteByte(0x1F)
	}
	b.WriteByte(0xFF)
	b.WriteByte(0xE1)
	b.WriteByte(byte(len(sps) >> 8))
	b.WriteByte(byte(len(sps)))
	b.Write(sps)
	b.WriteByte(1)
	b.WriteByte(byte(len(pps) >> 8))
	b.WriteByte(byte(len(pps)))
	b.Write(pps)
	return b.Bytes()
}

func buildASC(objType, freqIdx, ch int) []byte {
	return []byte{
		byte((objType << 3) | ((freqIdx >> 1) & 0x07)),
		byte(((freqIdx & 1) << 7) | (ch << 3)),
	}
}

func parsePAT(p []byte) int {
	if len(p) < 12 {
		return -1
	}
	s := 1 + int(p[0])
	if s+11 > len(p) || p[s] != 0x00 {
		return -1
	}
	prog := int(p[s+8])<<8 | int(p[s+9])
	pid := int(p[s+10]&0x1F)<<8 | int(p[s+11])
	if prog != 0 && pid > 0 {
		return pid
	}
	return -1
}

// 返回 {videoPid, audioPid, videoType, audioType}
func parsePMT(p []byte) []int {
	if len(p) < 16 {
		return nil
	}
	s := 1 + int(p[0])
	if s+12 > len(p) || p[s] != 0x02 {
		return nil
	}
	secLen := int(p[s+1]&0x0F)<<8 | int(p[s+2])
	end := s + 3 + secLen - 4
	if end > len(p) {
		end = len(p)
	}
	infoLen := int(p[s+10]&0x0F)<<8 | int(p[s+11])
	pos := s + 12 + infoLen
	vPid, aPid, vType, aType := -1, -1, 0, 0
	for pos+5 <= end {
		typ := int(p[pos])
		pid := int(p[pos+1]&0x1F)<<8 | int(p[pos+2])
		esLen := int(p[pos+3]&0x0F)<<8 | int(p[pos+4])
		if typ == 0x1B || typ == 0x24 {
			vPid, vType = pid, typ
		} else if typ == 0x0F || typ == 0x11 {
			aPid, aType = pid, typ
		}
		pos += 5 + esLen
	}
	return []int{vPid, aPid, vType, aType}
}

// RemuxTS 把 HLS 录下来的 .ts 无损转成 MP4。
// wallMs 为真实录制时长（墙钟），用于校准时长；≤0 表示不校准。
func RemuxTS(src remuxSource, out io.Writer, wallMs int64) (RemuxResult, error) {
	f := newFirst()
	f.wallMs = wallMs
	if err := walkTS(src, &tsFirst{f}); err != nil {
		return RemuxResult{}, err
	}
	f.rescaleToWall()
	if f.avcC == nil || f.videoCount == 0 {
		r := f.result()
		if f.unsupported {
			r.Message = "HLS 流不是 H.264（如 H.265 / fMP4），已保留原始文件"
		} else {
			r.Message = "TS 里缺少 H.264 序列参数，已保留原始文件"
		}
		return r, nil
	}
	m, err := f.buildMux()
	if err != nil {
		return f.result(), nil
	}
	sp := &tsSecond{src: src}
	err = m.WriteTo(out, func(w io.Writer) error {
		sp.out = w
		return walkTS(sp.src, sp)
	})
	if err != nil {
		return RemuxResult{}, err
	}
	msg := "已生成 MP4（仅视频轨）"
	if f.asc != nil && f.audioCount > 0 {
		msg = "已生成 MP4（H.264 + AAC）"
	}
	return finishResult(f, msg), nil
}

/* ==================== SPS 分辨率解析 ==================== */

type bitReader struct {
	d   []byte
	bit int
}

func (br *bitReader) u(n int) int {
	v := 0
	for i := 0; i < n; i++ {
		idx := br.bit >> 3
		b := 0
		if idx < len(br.d) {
			b = int(br.d[idx]) & 0xFF
		}
		v = v<<1 | ((b >> (7 - (br.bit & 7))) & 1)
		br.bit++
	}
	return v
}

func (br *bitReader) ue() int {
	z := 0
	for z < 32 && br.u(1) == 0 {
		z++
	}
	if z == 0 {
		return 0
	}
	base := int64(0x7FFFFFFF)
	if z < 31 {
		base = (int64(1) << z) - 1
	}
	return int(base + int64(br.u(z)))
}

func (br *bitReader) se() int {
	k := br.ue()
	sign := -1
	if k&1 == 1 {
		sign = 1
	}
	return (k + 1) / 2 * sign
}

func spsSize(avcC []byte) []int {
	defer func() { _ = recover() }()
	if len(avcC) < 7 {
		return nil
	}
	numSps := avcC[5] & 0x1F
	if numSps == 0 || len(avcC) < 8 {
		return nil
	}
	ln := int(avcC[6])<<8 | int(avcC[7])
	if ln <= 0 || 8+ln > len(avcC) {
		return nil
	}
	sps := avcC[8 : 8+ln]
	rbsp := make([]byte, 0, len(sps))
	for i := 1; i < len(sps); i++ {
		if i+2 < len(sps) && sps[i] == 0 && sps[i+1] == 0 && sps[i+2] == 3 {
			rbsp = append(rbsp, 0, 0)
			i += 2
		} else {
			rbsp = append(rbsp, sps[i])
		}
	}
	br := &bitReader{d: rbsp}
	profile := br.u(8)
	br.u(8)
	br.u(8)
	br.ue()
	if profile == 100 || profile == 110 || profile == 122 || profile == 244 ||
		profile == 44 || profile == 83 || profile == 86 || profile == 118 ||
		profile == 128 || profile == 138 || profile == 139 || profile == 134 || profile == 135 {
		chroma := br.ue()
		if chroma == 3 {
			br.u(1)
		}
		br.ue()
		br.ue()
		br.u(1)
		if br.u(1) != 0 {
			cnt := 8
			if chroma == 3 {
				cnt = 12
			}
			for i := 0; i < cnt; i++ {
				if br.u(1) != 0 {
					sz := 16
					if i >= 6 {
						sz = 64
					}
					last, next := 8, 8
					for j := 0; j < sz; j++ {
						if next != 0 {
							next = (last + br.se() + 256) % 256
						}
						if next != 0 {
							last = next
						}
					}
				}
			}
		}
	}
	br.ue()
	poc := br.ue()
	if poc == 0 {
		br.ue()
	} else if poc == 1 {
		br.u(1)
		br.se()
		br.se()
		k := br.ue()
		for i := 0; i < k && i < 64; i++ {
			br.se()
		}
	}
	br.ue()
	br.u(1)
	wMbs := br.ue() + 1
	hMap := br.ue() + 1
	frameMbsOnly := br.u(1)
	if frameMbsOnly == 0 {
		br.u(1)
	}
	br.u(1)
	cl, cr, ct, cb := 0, 0, 0, 0
	if br.u(1) != 0 {
		cl, cr, ct, cb = br.ue(), br.ue(), br.ue(), br.ue()
	}
	w := wMbs*16 - (cl+cr)*2
	h := (2-frameMbsOnly)*hMap*16 - (ct+cb)*2*(2-frameMbsOnly)
	if w > 0 && h > 0 {
		return []int{w, h}
	}
	return nil
}
