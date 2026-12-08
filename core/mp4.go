package main

import (
	"bytes"
	"errors"
	"io"
)

// Mp4Muxer 只做容器重写：H.264/AVC + AAC 裸 sample 打包成 MP4，不重编码。
// moov 位于文件头（等价 faststart），偏移一律 co64，支持 >4GB 的长录制。
// 两遍式：先算 moov 精确长度与 sample 偏移，再流式写 mdat，不需要可 seek 的输出。
type mp4Sample struct {
	size int
	dts  int64 // 视频为毫秒；音频为该轨 timescale(采样率) 刻度
	cts  int64
	sync bool
}

type mp4Ref struct {
	video bool
	idx   int
}

type Mp4Muxer struct {
	video, audio  []mp4Sample
	order         []mp4Ref
	avcC, asc     []byte
	width, height int
	sampleRate    int
	channels      int
}

const videoTimescale = 1000
const aacFrameSamples = 1024

func (m *Mp4Muxer) SetVideo(avcC []byte, w, h int) {
	m.avcC = avcC
	m.width, m.height = w, h
}

func (m *Mp4Muxer) SetAudio(asc []byte, rate, ch int) {
	m.asc = asc
	if rate > 0 {
		m.sampleRate = rate
	} else if m.sampleRate == 0 {
		m.sampleRate = 48000
	}
	if ch > 0 {
		m.channels = ch
	} else if m.channels == 0 {
		m.channels = 2
	}
}

func (m *Mp4Muxer) AddVideo(size int, dts int64, sync bool, cts int64) {
	if size <= 0 {
		return
	}
	m.order = append(m.order, mp4Ref{true, len(m.video)})
	m.video = append(m.video, mp4Sample{size, dts, cts, sync})
}

func (m *Mp4Muxer) AddAudio(size int, pts int64) {
	if size <= 0 {
		return
	}
	m.order = append(m.order, mp4Ref{false, len(m.audio)})
	m.audio = append(m.audio, mp4Sample{size: size, dts: pts})
}

func (m *Mp4Muxer) HasVideo() bool { return m.avcC != nil && len(m.video) > 0 }
func (m *Mp4Muxer) HasAudio() bool { return m.asc != nil && len(m.audio) > 0 }

// WriteTo 输出完整 MP4；payload 回调负责把所有 sample 的原始字节依次写出。
func (m *Mp4Muxer) WriteTo(w io.Writer, payload func(io.Writer) error) error {
	if !m.HasVideo() {
		return errors.New("没有可封装的 H.264 视频轨")
	}
	ftyp := m.ftyp()
	vOff := make([]int64, len(m.video))
	aOff := make([]int64, len(m.audio))
	var mdatPayload int64
	for _, s := range m.video {
		mdatPayload += int64(s.size)
	}
	for _, s := range m.audio {
		mdatPayload += int64(s.size)
	}
	mdatHeader := 8
	if mdatPayload+8 > 0xFFFFFFFF {
		mdatHeader = 16
	}
	// 第一遍用全 0 偏移探测 moov 长度（时长与偏移无关，长度恒定）
	probe := m.moov(make([]int64, len(m.video)), make([]int64, len(m.audio)))
	moovLen := len(probe)
	cursor := int64(len(ftyp) + moovLen + mdatHeader)
	for _, e := range m.order {
		s := m.sampleOf(e)
		if e.video {
			vOff[e.idx] = cursor
		} else {
			aOff[e.idx] = cursor
		}
		cursor += int64(s.size)
	}
	moov := m.moov(vOff, aOff)
	if len(moov) != moovLen {
		return errors.New("moov 长度不稳定，放弃封装")
	}
	if _, err := w.Write(ftyp); err != nil {
		return err
	}
	if _, err := w.Write(moov); err != nil {
		return err
	}
	if err := writeMdatHeader(w, mdatPayload+int64(mdatHeader), mdatHeader); err != nil {
		return err
	}
	return payload(w)
}

func (m *Mp4Muxer) sampleOf(e mp4Ref) mp4Sample {
	if e.video {
		return m.video[e.idx]
	}
	return m.audio[e.idx]
}

func writeMdatHeader(w io.Writer, total int64, header int) error {
	b := bytes.NewBuffer(make([]byte, 0, header))
	if header == 8 {
		u32(b, total)
		fourcc(b, "mdat")
	} else {
		u32(b, 1)
		fourcc(b, "mdat")
		u64(b, total)
	}
	_, err := w.Write(b.Bytes())
	return err
}

/* ---------------- moov ---------------- */

func (m *Mp4Muxer) moov(vOff, aOff []int64) []byte {
	dur := m.movieDuration()
	k := bytes.NewBuffer(nil)
	k.Write(m.mvhd(dur))
	k.Write(m.videoTrack(vOff, dur))
	if m.HasAudio() {
		k.Write(m.audioTrack(aOff, dur))
	}
	return box("moov", k.Bytes())
}

func (m *Mp4Muxer) movieDuration() int64 {
	d := trackDuration(m.video, videoTimescale)
	if m.HasAudio() {
		if a := trackDurationMs(m.audio, m.sampleRate); a > d {
			d = a
		}
	}
	if d < 1 {
		d = 1
	}
	return d
}

func trackDuration(s []mp4Sample, timescale int) int64 {
	if len(s) == 0 {
		return 0
	}
	var maxPts int64
	for _, x := range s {
		if p := x.dts + x.cts; p > maxPts {
			maxPts = p
		}
	}
	return maxPts + lastDelta(s, timescale)
}

func trackDurationMs(s []mp4Sample, rate int) int64 {
	if len(s) == 0 {
		return 0
	}
	last := s[len(s)-1].dts + lastAudioDelta(s)
	return last * 1000 / int64(rate)
}

func lastDelta(s []mp4Sample, timescale int) int64 {
	if len(s) < 2 {
		if timescale == videoTimescale {
			return 40
		}
		return aacFrameSamples
	}
	d := s[len(s)-1].dts - s[len(s)-2].dts
	if d > 0 {
		return d
	}
	return 1
}

func lastAudioDelta(s []mp4Sample) int64 {
	if len(s) < 2 {
		return aacFrameSamples
	}
	d := s[len(s)-1].dts - s[len(s)-2].dts
	if d > 0 {
		return d
	}
	return aacFrameSamples
}

func (m *Mp4Muxer) mvhd(dur int64) []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, 0)
	u32(b, 0)
	u32(b, videoTimescale)
	u32(b, minU32(dur))
	u32(b, 0x00010000)
	u16(b, 0x0100)
	u16(b, 0)
	u64(b, 0)
	matrix(b)
	for i := 0; i < 6; i++ {
		u32(b, 0)
	}
	if m.HasAudio() {
		u32(b, 3)
	} else {
		u32(b, 2)
	}
	return box("mvhd", b.Bytes())
}

func (m *Mp4Muxer) videoTrack(off []int64, dur int64) []byte {
	t := bytes.NewBuffer(nil)
	u32(t, 0x00000007)
	u32(t, 0)
	u32(t, 0)
	u32(t, 1)
	u32(t, 0)
	u32(t, minU32(dur))
	u64(t, 0)
	u16(t, 0)
	u16(t, 0)
	u16(t, 0)
	u16(t, 0)
	matrix(t)
	u32(t, int64(m.width)<<16)
	u32(t, int64(m.height)<<16)

	vd := trackDuration(m.video, videoTimescale)
	md := bytes.NewBuffer(nil)
	u32(md, 0)
	u32(md, 0)
	u32(md, 0)
	u32(md, videoTimescale)
	u32(md, minU32(vd))
	u16(md, 0x55C4)
	u16(md, 0)

	minf := bytes.NewBuffer(nil)
	minf.Write(m.vmhd())
	minf.Write(m.dinf())
	minf.Write(m.stbl(true, m.video, off, vd))

	mdia := bytes.NewBuffer(nil)
	mdia.Write(box("mdhd", md.Bytes()))
	mdia.Write(m.hdlr("vide", "VideoHandler"))
	mdia.Write(box("minf", minf.Bytes()))

	trak := bytes.NewBuffer(nil)
	trak.Write(box("tkhd", t.Bytes()))
	trak.Write(box("mdia", mdia.Bytes()))
	return box("trak", trak.Bytes())
}

func (m *Mp4Muxer) audioTrack(off []int64, dur int64) []byte {
	t := bytes.NewBuffer(nil)
	u32(t, 0x00000007)
	u32(t, 0)
	u32(t, 0)
	u32(t, 2)
	u32(t, 0)
	u32(t, minU32(dur))
	u64(t, 0)
	u16(t, 0)
	u16(t, 0)
	u16(t, 0x0100)
	u16(t, 0)
	matrix(t)
	u32(t, 0)
	u32(t, 0)

	ad := trackDuration(m.audio, m.sampleRate)
	md := bytes.NewBuffer(nil)
	u32(md, 0)
	u32(md, 0)
	u32(md, 0)
	u32(md, int64(m.sampleRate))
	u32(md, minU32(ad))
	u16(md, 0x55C4)
	u16(md, 0)

	minf := bytes.NewBuffer(nil)
	minf.Write(m.smhd())
	minf.Write(m.dinf())
	minf.Write(m.stbl(false, m.audio, off, ad))

	mdia := bytes.NewBuffer(nil)
	mdia.Write(box("mdhd", md.Bytes()))
	mdia.Write(m.hdlr("soun", "SoundHandler"))
	mdia.Write(box("minf", minf.Bytes()))

	trak := bytes.NewBuffer(nil)
	trak.Write(box("tkhd", t.Bytes()))
	trak.Write(box("mdia", mdia.Bytes()))
	return box("trak", trak.Bytes())
}

/* ---------------- stbl ---------------- */

func (m *Mp4Muxer) stbl(isVideo bool, samples []mp4Sample, off []int64, dur int64) []byte {
	b := bytes.NewBuffer(nil)
	b.Write(m.stsd(isVideo))
	b.Write(stts(samples))
	if isVideo {
		if hasCts(samples) {
			b.Write(ctts(samples))
		}
		b.Write(stss(samples))
	}
	b.Write(stsc(len(samples)))
	b.Write(stsz(samples))
	b.Write(co64(off))
	return box("stbl", b.Bytes())
}

func (m *Mp4Muxer) stsd(isVideo bool) []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, 1)
	if isVideo {
		b.Write(m.avc1())
	} else {
		b.Write(m.mp4a())
	}
	return box("stsd", b.Bytes())
}

func (m *Mp4Muxer) avc1() []byte {
	b := bytes.NewBuffer(nil)
	for i := 0; i < 6; i++ {
		u8(b, 0)
	}
	u16(b, 1)
	u16(b, 0)
	u16(b, 0)
	for i := 0; i < 3; i++ {
		u32(b, 0)
	}
	u16(b, int64(m.width))
	u16(b, int64(m.height))
	u32(b, 0x00480000)
	u32(b, 0x00480000)
	u32(b, 0)
	u16(b, 1)
	for i := 0; i < 32; i++ {
		u8(b, 0)
	}
	u16(b, 0x0018)
	u16(b, 0xFFFF)
	b.Write(box("avcC", m.avcC))
	return box("avc1", b.Bytes())
}

func (m *Mp4Muxer) mp4a() []byte {
	b := bytes.NewBuffer(nil)
	for i := 0; i < 6; i++ {
		u8(b, 0)
	}
	u16(b, 1)
	u32(b, 0)
	u32(b, 0)
	u16(b, int64(m.channels))
	u16(b, 16)
	u16(b, 0)
	u16(b, 0)
	u32(b, (int64(m.sampleRate)&0xFFFF)<<16)
	b.Write(m.esds())
	return box("mp4a", b.Bytes())
}

func (m *Mp4Muxer) esds() []byte {
	dsi := bytes.NewBuffer(nil)
	u8(dsi, 0x05)
	u8(dsi, len(m.asc))
	dsi.Write(m.asc)

	dec := bytes.NewBuffer(nil)
	u8(dec, 0x04)
	u8(dec, 13+dsi.Len())
	u8(dec, 0x40)
	u8(dec, 0x15)
	u8(dec, 0)
	u8(dec, 0)
	u8(dec, 0)
	u32(dec, 0)
	u32(dec, 0)
	dec.Write(dsi.Bytes())

	sl := []byte{0x06, 0x01, 0x02}
	es := bytes.NewBuffer(nil)
	u8(es, 0x03)
	u8(es, 3+dec.Len()+len(sl))
	u16(es, 0)
	u8(es, 0)
	es.Write(dec.Bytes())
	es.Write(sl)

	b := bytes.NewBuffer(nil)
	u32(b, 0)
	b.Write(es.Bytes())
	return box("esds", b.Bytes())
}

func stts(s []mp4Sample) []byte {
	body := bytes.NewBuffer(nil)
	entries := 0
	prev := int64(-1)
	var run int64
	for i := range s {
		d := sampleDelta(s, i)
		if prev >= 0 && d == prev {
			run++
			continue
		}
		if prev >= 0 {
			u32(body, run)
			u32(body, prev)
			entries++
		}
		prev, run = d, 1
	}
	if prev >= 0 {
		u32(body, run)
		u32(body, prev)
		entries++
	}
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, int64(entries))
	b.Write(body.Bytes())
	return box("stts", b.Bytes())
}

func sampleDelta(s []mp4Sample, i int) int64 {
	if i+1 < len(s) {
		d := s[i+1].dts - s[i].dts
		if d > 0 && d < 0xFFFFFFFF {
			return d
		}
	}
	return 1
}

func hasCts(s []mp4Sample) bool {
	for _, x := range s {
		if x.cts != 0 {
			return true
		}
	}
	return false
}

// ctts version 1：offset 为有符号值，表示 PTS-DTS（B 帧重排序）。
func ctts(s []mp4Sample) []byte {
	body := bytes.NewBuffer(nil)
	entries := 0
	const unset = int64(-1 << 62)
	prev := unset
	var run int64
	for _, x := range s {
		if prev != unset && x.cts == prev {
			run++
			continue
		}
		if prev != unset {
			u32(body, run)
			u32(body, prev)
			entries++
		}
		prev, run = x.cts, 1
	}
	if prev != unset {
		u32(body, run)
		u32(body, prev)
		entries++
	}
	b := bytes.NewBuffer(nil)
	u32(b, 1)
	u32(b, int64(entries))
	b.Write(body.Bytes())
	return box("ctts", b.Bytes())
}

func stss(s []mp4Sample) []byte {
	body := bytes.NewBuffer(nil)
	n := 0
	for i, x := range s {
		if x.sync {
			n++
			u32(body, int64(i+1))
		}
	}
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, int64(n))
	b.Write(body.Bytes())
	return box("stss", b.Bytes())
}

func stsc(count int) []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	if count == 0 {
		u32(b, 0)
	} else {
		u32(b, 1)
		u32(b, 1)
		u32(b, 1)
		u32(b, 1)
	}
	return box("stsc", b.Bytes())
}

func stsz(s []mp4Sample) []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, 0)
	u32(b, int64(len(s)))
	for _, x := range s {
		u32(b, int64(x.size))
	}
	return box("stsz", b.Bytes())
}

func co64(off []int64) []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, int64(len(off)))
	for _, o := range off {
		u64(b, o)
	}
	return box("co64", b.Bytes())
}

/* ---------------- 小 box ---------------- */

func (m *Mp4Muxer) vmhd() []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 1)
	u16(b, 0)
	u16(b, 0)
	u16(b, 0)
	u16(b, 0)
	return box("vmhd", b.Bytes())
}

func (m *Mp4Muxer) smhd() []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u16(b, 0)
	u16(b, 0)
	return box("smhd", b.Bytes())
}

func (m *Mp4Muxer) dinf() []byte {
	url := bytes.NewBuffer(nil)
	u32(url, 1)
	ref := bytes.NewBuffer(nil)
	u32(ref, 0)
	u32(ref, 1)
	ref.Write(box("url ", url.Bytes()))
	return box("dinf", box("dref", ref.Bytes()))
}

func (m *Mp4Muxer) hdlr(typ, name string) []byte {
	b := bytes.NewBuffer(nil)
	u32(b, 0)
	u32(b, 0)
	fourcc(b, typ)
	for i := 0; i < 3; i++ {
		u32(b, 0)
	}
	b.WriteString(name)
	u8(b, 0)
	return box("hdlr", b.Bytes())
}

func (m *Mp4Muxer) ftyp() []byte {
	b := bytes.NewBuffer(nil)
	fourcc(b, "isom")
	u32(b, 0x00000200)
	fourcc(b, "isom")
	fourcc(b, "iso2")
	fourcc(b, "avc1")
	fourcc(b, "mp41")
	return box("ftyp", b.Bytes())
}

func matrix(b *bytes.Buffer) {
	u32(b, 0x00010000)
	u32(b, 0)
	u32(b, 0)
	u32(b, 0)
	u32(b, 0x00010000)
	u32(b, 0)
	u32(b, 0)
	u32(b, 0)
	u32(b, 0x40000000)
}

/* ---------------- 字节工具 ---------------- */

func box(typ string, parts ...[]byte) []byte {
	n := 8
	for _, p := range parts {
		n += len(p)
	}
	b := bytes.NewBuffer(make([]byte, 0, n))
	u32(b, int64(n))
	fourcc(b, typ)
	for _, p := range parts {
		b.Write(p)
	}
	return b.Bytes()
}

func u8(b *bytes.Buffer, v int) { b.WriteByte(byte(v)) }

func u16(b *bytes.Buffer, v int64) {
	b.WriteByte(byte(v >> 8))
	b.WriteByte(byte(v))
}

func u32(b *bytes.Buffer, v int64) {
	b.WriteByte(byte(v >> 24))
	b.WriteByte(byte(v >> 16))
	b.WriteByte(byte(v >> 8))
	b.WriteByte(byte(v))
}

func u64(b *bytes.Buffer, v int64) {
	u32(b, v>>32)
	u32(b, v&0xFFFFFFFF)
}

func fourcc(b *bytes.Buffer, s string) {
	for i := 0; i < 4; i++ {
		if i < len(s) {
			b.WriteByte(s[i])
		} else {
			b.WriteByte(' ')
		}
	}
}

func minU32(v int64) int64 {
	if v > 0xFFFFFFFF {
		return 0xFFFFFFFF
	}
	return v
}
