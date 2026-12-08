package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

/* 录制引擎：HTTP-FLV / HLS 原始码流直落盘，录完自动无损转 MP4。
 * 性能：256KB 缓冲 IO、连接复用、context 取消即时停止、按需重新取流（流地址有时效）。
 */

var streamClient = &http.Client{
	Transport: &http.Transport{
		Proxy:                 http.ProxyFromEnvironment,
		MaxIdleConns:          16,
		MaxIdleConnsPerHost:   4,
		IdleConnTimeout:       60 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ResponseHeaderTimeout: 15 * time.Second,
		DialContext: (&net.Dialer{
			Timeout:   10 * time.Second,
			KeepAlive: 30 * time.Second,
		}).DialContext,
	},
}

type Config struct {
	SaveDir    string `json:"saveDir"`
	MP4        bool   `json:"mp4"`
	KeepSource bool   `json:"keepSource"`
	Cookie     string `json:"cookie"`
	Platform   string `json:"platform"`
	Qn         int    `json:"qn"`
}

type FileItem struct {
	Name     string `json:"name"`
	Path     string `json:"path"`
	Quality  string `json:"quality"`
	Size     int64  `json:"size"`
	Duration int64  `json:"duration"`
	Time     int64  `json:"time"`
}

type Anchor struct {
	Platform string `json:"platform"`
	Room     string `json:"room"`
	UName    string `json:"uname"`
	Title    string `json:"title"`
	Quality  string `json:"quality"`
	Qn       int    `json:"qn"`
	Time     int64  `json:"time"`
	Count    int    `json:"count"`
}

type Store struct {
	mu      sync.Mutex
	path    string
	Config  Config     `json:"config"`
	Files   []FileItem `json:"files"`
	Anchors []Anchor   `json:"anchors"`
}

func defaultSaveDir() string {
	home, err := os.UserHomeDir()
	if err != nil {
		return "Gstar录屏"
	}
	return filepath.Join(home, "Videos", "Gstar录屏")
}

func dirWritable(d string) bool {
	f := filepath.Join(d, ".gstar_write_test")
	if err := os.WriteFile(f, []byte("1"), 0600); err != nil {
		return false
	}
	_ = os.Remove(f)
	return true
}

func dataDir() string {
	if exe, err := os.Executable(); err == nil {
		d := filepath.Dir(exe)
		if dirWritable(d) {
			return filepath.Join(d, "GstarData")
		}
	}
	if c, err := os.UserConfigDir(); err == nil {
		return filepath.Join(c, "Gstar录屏")
	}
	return "GstarData"
}

func LoadStore(dirFlag string) *Store {
	d := dataDir()
	_ = os.MkdirAll(d, 0755)
	s := &Store{path: filepath.Join(d, "config.json")}
	s.Config = Config{
		SaveDir: defaultSaveDir(), MP4: true, KeepSource: false,
		Platform: "bili", Qn: 10000,
	}
	if b, err := os.ReadFile(s.path); err == nil {
		_ = json.Unmarshal(b, s)
	}
	if dirFlag != "" {
		s.Config.SaveDir = dirFlag
	}
	if s.Config.SaveDir == "" {
		s.Config.SaveDir = defaultSaveDir()
	}
	if s.Config.Platform == "" {
		s.Config.Platform = "bili"
	}
	if s.Config.Qn == 0 {
		s.Config.Qn = 10000
	}
	_ = os.MkdirAll(s.Config.SaveDir, 0755)
	return s
}

func (s *Store) Save() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	b, err := json.MarshalIndent(s, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, s.path)
}

func (s *Store) Snapshot() (Config, []FileItem, []Anchor) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.Config
	f := append([]FileItem(nil), s.Files...)
	a := append([]Anchor(nil), s.Anchors...)
	return c, f, a
}

func (s *Store) UpdateConfig(fn func(*Config)) Config {
	s.mu.Lock()
	fn(&s.Config)
	c := s.Config
	s.mu.Unlock()
	_ = os.MkdirAll(c.SaveDir, 0755)
	_ = s.Save()
	return c
}

func (s *Store) addFile(it FileItem) {
	s.mu.Lock()
	s.Files = append([]FileItem{it}, s.Files...)
	if len(s.Files) > 80 {
		s.Files = s.Files[:80]
	}
	s.mu.Unlock()
	_ = s.Save()
}

func (s *Store) addAnchor(a Anchor) {
	s.mu.Lock()
	hit := -1
	for i := range s.Anchors {
		if s.Anchors[i].Platform == a.Platform && s.Anchors[i].Room == a.Room {
			hit = i
			break
		}
	}
	if hit >= 0 {
		x := s.Anchors[hit]
		x.Count++
		x.Time = a.Time
		if a.UName != "" {
			x.UName = a.UName
		}
		if a.Quality != "" {
			x.Quality = a.Quality
		}
		x.Qn = a.Qn
		s.Anchors = append(s.Anchors[:hit], s.Anchors[hit+1:]...)
		s.Anchors = append([]Anchor{x}, s.Anchors...)
	} else {
		a.Count = 1
		s.Anchors = append([]Anchor{a}, s.Anchors...)
	}
	if len(s.Anchors) > 50 {
		s.Anchors = s.Anchors[:50]
	}
	s.mu.Unlock()
	_ = s.Save()
}

func (s *Store) removeAnchor(platform, room string) {
	s.mu.Lock()
	out := s.Anchors[:0]
	for _, a := range s.Anchors {
		if !(a.Platform == platform && a.Room == room) {
			out = append(out, a)
		}
	}
	s.Anchors = out
	s.mu.Unlock()
	_ = s.Save()
}

/* ---------------- 状态 ---------------- */

type Status struct {
	Running       bool    `json:"running"`
	Converting    bool    `json:"converting"`
	Status        string  `json:"status"`
	Quality       string  `json:"quality"`
	Platform      string  `json:"platform"`
	Label         string  `json:"label"`
	Bytes         int64   `json:"bytes"`
	StartAt       int64   `json:"startAt"`
	Kbps          float64 `json:"kbps"`
	Reconnects    int     `json:"reconnects"`
	Path          string  `json:"path"`
	LastError     string  `json:"lastError"`
	lastRateAt    int64   `json:"-"`
	lastRateBytes int64   `json:"-"`
}

type StartReq struct {
	Platform string `json:"platform"`
	Input    string `json:"input"`
	Direct   string `json:"direct"`
	Cookie   string `json:"cookie"`
	Qn       int    `json:"qn"`
}

type Recorder struct {
	store  *Store
	mu     sync.RWMutex
	st     Status
	cancel context.CancelFunc
	req    StartReq
}

func NewRecorder(s *Store) *Recorder {
	return &Recorder{store: s}
}

func (r *Recorder) Status() Status {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.st
}

func (r *Recorder) set(fn func(*Status)) {
	r.mu.Lock()
	fn(&r.st)
	r.mu.Unlock()
}

func (r *Recorder) Start(req StartReq) error {
	if r.Status().Running {
		return errors.New("正在录制中，请先停止")
	}
	if !knownPlatform(req.Platform) {
		return errors.New("未知平台")
	}
	_, _, _ = r.store.Snapshot()
	ctx, cancel := context.WithCancel(context.Background())
	r.mu.Lock()
	r.cancel = cancel
	r.req = req
	r.st = Status{
		Running: true, Status: "连接中", Quality: "请求中",
		Platform: req.Platform, StartAt: time.Now().UnixMilli(),
	}
	r.mu.Unlock()
	go r.recordLoop(ctx, req)
	return nil
}

func (r *Recorder) Stop() {
	r.mu.RLock()
	c := r.cancel
	running := r.st.Running
	r.mu.RUnlock()
	if c != nil {
		c()
	}
	if running {
		r.set(func(s *Status) { s.Status = "正在保存…" })
	}
}

var reUnsafe = regexp.MustCompile(`[\\/:*?"<>|\r\n\t]`)
var reHlsMap = regexp.MustCompile(`#EXT-X-MAP:[^\n]*URI="([^"]+)"`)
var reHlsTarget = regexp.MustCompile(`#EXT-X-TARGETDURATION:(\d+)`)

func safeName(s string, limit int) string {
	s = strings.TrimSpace(reUnsafe.ReplaceAllString(s, "_"))
	runes := []rune(s)
	if len(runes) > limit {
		s = string(runes[:limit])
	}
	if strings.TrimSpace(s) == "" {
		s = "live"
	}
	return s
}

func (r *Recorder) recordLoop(ctx context.Context, req StartReq) {
	cfg, _, _ := r.store.Snapshot()
	label := platformName(req.Platform)
	var src *StreamInfo
	var room *RoomInfo
	var resolveErr error

	// 先解析一次，拿标题/昵称（用于文件名与界面）
	room, resolveErr = ResolveRoom(req.Platform, req.Input, req.Direct, req.Cookie, req.Qn)
	if resolveErr == nil && room != nil {
		label = room.label()
		if room.Stream != nil {
			src = room.Stream
		}
	}
	r.set(func(s *Status) {
		s.Label = label
		if resolveErr != nil {
			s.LastError = resolveErr.Error()
			s.Status = "等待流地址"
		}
	})

	ext := ".flv"
	if src != nil && src.Kind == "hls" {
		ext = ".ts"
	}
	ts := time.Now().Format("20060102_150405")
	base := platformName(req.Platform) + "_" + safeName(label, 24) + "_" + ts
	fileName := base + ext
	outPath := filepath.Join(cfg.SaveDir, fileName)
	f, err := os.OpenFile(outPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0644)
	if err != nil {
		r.fail(fmt.Sprintf("创建文件失败：%v", err))
		return
	}
	bw := bufio.NewWriterSize(f, 256*1024)
	r.set(func(s *Status) { s.Path = outPath })

	var wroteAny bool
	fail := 0
	seen := make(map[string]bool)
	var order []string
	lastDataAt := time.Now() // 最近一次真正写出字节的时刻
	endVotes := 0            // 连续判定「直播已结束」的次数，防接口抖动误判
	autoEnded := false

	for ctx.Err() == nil {
		cycleStartBytes := r.Status().Bytes

		if src == nil || len(src.URLs) == 0 {
			if room, resolveErr = ResolveRoom(req.Platform, req.Input, req.Direct, req.Cookie, req.Qn); resolveErr == nil && room != nil {
				src = room.Stream
				if room.label() != "" {
					r.set(func(s *Status) { s.Label = room.label() })
				}
			} else if resolveErr != nil {
				r.set(func(s *Status) { s.LastError = resolveErr.Error() })
			}
		}
		if src != nil && len(src.URLs) > 0 {
			r.set(func(s *Status) {
				s.Status = "录制中"
				s.Quality = src.Quality
				s.LastError = ""
			})
			ok := false
			if src.Kind == "hls" {
				ok = r.pumpHLS(ctx, src, bw, seen, &order)
			} else {
				for _, u := range src.URLs {
					if ctx.Err() != nil {
						break
					}
					if r.pumpFLV(ctx, u, src, bw, wroteAny) {
						ok = true
						wroteAny = true
						break
					}
				}
			}
			if ok {
				wroteAny = true
				fail = 0
			} else {
				fail++
			}
		} else {
			fail++
			r.set(func(s *Status) { s.Status = "等待流地址 / 续流中" })
		}

		// 只有真正写出的字节在增长，才算这一轮仍在录制
		grew := r.Status().Bytes > cycleStartBytes
		if grew {
			lastDataAt = time.Now()
		}
		if ctx.Err() != nil {
			break
		}

		// 直播结束检测：区分临时断流（续录）与主播真正下播（自动停止并保存）
		if r.liveEnded(req, lastDataAt, grew, wroteAny) {
			endVotes++
		} else {
			endVotes = 0
		}
		if endVotes >= 2 {
			r.set(func(s *Status) { s.Status = "直播已结束 · 正在保存…" })
			autoEnded = true
			break
		}

		r.set(func(s *Status) { s.Reconnects++; s.Status = "续流中（刷新流地址）" })
		src = nil // 流地址有时效，重连时强制重新取流
		if !sleepCtx(ctx, time.Duration(minInt(1500+fail*1500, 12000))*time.Millisecond) {
			break
		}
	}
	_ = bw.Flush()
	_ = f.Close()
	r.finish(ctx, req, outPath, label, ext, wroteAny, autoEnded)
}

// liveEnded 判定这一轮续流是「临时断流」还是「直播已结束」。
// 能查询开播状态的平台（B站/斗鱼/快手/虎牙）以官方状态为准；
// 抖音与粘贴流地址无法查询时，用「长时间无新数据」保守判定，避免误停正常直播。
func (r *Recorder) liveEnded(req StartReq, lastDataAt time.Time, grew, wroteAny bool) bool {
	if grew {
		return false
	}
	idle := time.Since(lastDataAt)
	if idle < 3*time.Second {
		return false
	}
	live, known := LiveStatus(req.Platform, req.Input, req.Direct, req.Cookie)
	if known {
		// 平台明确返回未开播，且已连续一小段时间无数据 → 判定下播
		return !live && idle >= 6*time.Second
	}
	// 无法查询状态：录到过数据但长时间无新增 → 认为直播结束
	if wroteAny {
		return idle >= 60*time.Second
	}
	// 从未录到数据且长时间连不上 → 不无限空转
	return idle >= 90*time.Second
}

func (r *Recorder) fail(msg string) {
	r.set(func(s *Status) {
		s.Running = false
		s.Status = msg
		s.LastError = msg
	})
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

func (r *Recorder) streamRequest(ctx context.Context, rawURL string, st *StreamInfo) (*http.Request, error) {
	req, err := http.NewRequestWithContext(ctx, "GET", rawURL, nil)
	if err != nil {
		return nil, err
	}
	ua := st.UA
	if ua == "" {
		ua = desktopUA
	}
	req.Header.Set("User-Agent", ua)
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Accept-Language", "zh-CN,zh;q=0.9")
	if st.Referer != "" {
		req.Header.Set("Referer", st.Referer)
	}
	if st.Cookie != "" {
		req.Header.Set("Cookie", st.Cookie)
	}
	return req, nil
}

func (r *Recorder) pumpFLV(ctx context.Context, rawURL string, st *StreamInfo, out io.Writer, skipHeader bool) bool {
	req, err := r.streamRequest(ctx, rawURL, st)
	if err != nil {
		return false
	}
	resp, err := streamClient.Do(req)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		r.set(func(s *Status) { s.LastError = fmt.Sprintf("CDN 返回 HTTP %d", resp.StatusCode) })
		return false
	}
	br := bufio.NewReaderSize(resp.Body, 64*1024)
	if skipHeader {
		head := make([]byte, 13)
		if n, _ := io.ReadFull(br, head); n > 0 {
			if !(n == 13 && head[0] == 'F' && head[1] == 'L' && head[2] == 'V') {
				_, _ = out.Write(head[:n])
				r.addBytes(int64(n))
			}
		}
	}
	buf := make([]byte, 64*1024)
	for ctx.Err() == nil {
		n, err := br.Read(buf)
		if n > 0 {
			if _, e := out.Write(buf[:n]); e != nil {
				return false
			}
			r.addBytes(int64(n))
		}
		if err != nil {
			break
		}
	}
	_ = bwFlush(out)
	return true
}

func bwFlush(w io.Writer) error {
	if b, ok := w.(*bufio.Writer); ok {
		return b.Flush()
	}
	return nil
}

func (r *Recorder) addBytes(n int64) {
	now := time.Now().UnixMilli()
	r.mu.Lock()
	r.st.Bytes += n
	if r.st.lastRateAt == 0 {
		r.st.lastRateAt, r.st.lastRateBytes = now, r.st.Bytes
	} else if now-r.st.lastRateAt >= 1000 {
		elapsed := float64(now-r.st.lastRateAt) / 1000.0
		r.st.Kbps = float64(r.st.Bytes-r.st.lastRateBytes) * 8.0 / elapsed / 1000.0
		r.st.lastRateAt, r.st.lastRateBytes = now, r.st.Bytes
	}
	r.mu.Unlock()
}

func (r *Recorder) pumpHLS(ctx context.Context, st *StreamInfo, out io.Writer, seen map[string]bool, order *[]string) bool {
	playlist := st.URLs[0]
	gotAny, initWritten, emptyRounds := false, false, 0
	for ctx.Err() == nil {
		req, err := r.streamRequest(ctx, playlist, st)
		if err != nil {
			return gotAny
		}
		resp, err := streamClient.Do(req)
		if err != nil {
			return gotAny
		}
		body, err := io.ReadAll(io.LimitReader(resp.Body, 2*1024*1024))
		_ = resp.Body.Close()
		if err != nil {
			return gotAny
		}
		text := string(body)
		if !strings.Contains(text, "#EXTM3U") {
			return gotAny
		}
		if v := pickVariant(text, playlist); v != "" {
			playlist = v
			continue
		}
		if !initWritten {
			if m := reHlsMap.FindStringSubmatch(text); m != nil {
				if init := absURL(playlist, m[1]); init != "" {
					if seg := r.getSegment(ctx, init, st); len(seg) > 0 {
						_, _ = out.Write(seg)
						r.addBytes(int64(len(seg)))
						gotAny = true
					}
				}
			}
			initWritten = true
		}
		newSegs := 0
		for _, line := range strings.Split(strings.ReplaceAll(text, "\r\n", "\n"), "\n") {
			if ctx.Err() != nil {
				break
			}
			line = strings.TrimSpace(line)
			segURL := absURL(playlist, line)
			if segURL == "" || seen[segURL] {
				continue
			}
			if seg := r.getSegment(ctx, segURL, st); len(seg) > 0 {
				_, _ = out.Write(seg)
				r.addBytes(int64(len(seg)))
				gotAny, newSegs = true, newSegs+1
			}
			seen[segURL] = true
			*order = append(*order, segURL)
			if len(*order) > 3000 {
				for i := 0; i < 800; i++ {
					delete(seen, (*order)[i])
				}
				*order = (*order)[800:]
			}
		}
		_ = bwFlush(out)
		if strings.Contains(text, "#EXT-X-ENDLIST") {
			return gotAny
		}
		if newSegs == 0 {
			emptyRounds++
			if emptyRounds >= 10 {
				return gotAny
			}
		} else {
			emptyRounds = 0
		}
		wait := time.Duration(targetDuration(text)) * time.Millisecond
		if !sleepCtx(ctx, wait) {
			return gotAny
		}
	}
	return gotAny
}

func (r *Recorder) getSegment(ctx context.Context, rawURL string, st *StreamInfo) []byte {
	req, err := r.streamRequest(ctx, rawURL, st)
	if err != nil {
		return nil
	}
	resp, err := streamClient.Do(req)
	if err != nil {
		return nil
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 32*1024*1024))
	if err != nil {
		return nil
	}
	return b
}

func targetDuration(text string) int {
	m := reHlsTarget.FindStringSubmatch(text)
	sec := 2
	if m != nil {
		if v, err := strconv.Atoi(m[1]); err == nil {
			sec = v
		}
	}
	if sec < 1 {
		sec = 1
	}
	if sec > 10 {
		sec = 10
	}
	ms := sec*1000 - 200
	if ms < 500 {
		ms = 500
	}
	return ms
}

/* ---------------- 录制结束 → MP4 ---------------- */

func (r *Recorder) finish(ctx context.Context, req StartReq, srcPath, label, ext string, wroteAny, autoEnded bool) {
	cfg, _, _ := r.store.Snapshot()
	fi, err := os.Stat(srcPath)
	size := int64(0)
	if err == nil {
		size = fi.Size()
	}
	duration := time.Now().UnixMilli() - r.Status().StartAt
	if size == 0 || !wroteAny {
		_ = os.Remove(srcPath)
		r.set(func(s *Status) {
			s.Running = false
			s.Status = "未录制到数据"
		})
		return
	}
	finalName := filepath.Base(srcPath)
	finalPath := srcPath
	finalSize := size
	quality := r.Status().Quality

	if cfg.MP4 {
		r.set(func(s *Status) { s.Converting = true; s.Status = "正在生成 MP4…" })
		mp4Name := safeName(label, 24) + "_" + time.Now().Format("20060102_150405") + ".mp4"
		mp4Path := filepath.Join(cfg.SaveDir, mp4Name)
		out, e := os.OpenFile(mp4Path, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0644)
		if e == nil {
			bw := bufio.NewWriterSize(out, 256*1024)
			var res RemuxResult
			if strings.HasSuffix(srcPath, ".ts") {
				res, e = RemuxTS(fileSource{srcPath}, bw, duration)
			} else {
				res, e = RemuxFLV(fileSource{srcPath}, bw, duration)
			}
			_ = bw.Flush()
			_ = out.Close()
			if e != nil {
				_ = os.Remove(mp4Path)
				r.set(func(s *Status) { s.LastError = "MP4 生成失败：" + e.Error() + "，已保留原始文件" })
			} else if !res.OK {
				_ = os.Remove(mp4Path)
				r.set(func(s *Status) { s.LastError = res.Message })
			} else {
				finalName, finalPath = mp4Name, mp4Path
				if s2, e2 := os.Stat(mp4Path); e2 == nil {
					finalSize = s2.Size()
				}
				if !cfg.KeepSource {
					_ = os.Remove(srcPath)
				}
				r.set(func(s *Status) { s.LastError = "" })
			}
		}
		r.set(func(s *Status) { s.Converting = false })
	}

	r.store.addFile(FileItem{
		Name: finalName, Path: finalPath, Quality: quality,
		Size: finalSize, Duration: duration, Time: time.Now().UnixMilli(),
	})
	roomKey := req.Input
	if req.Direct != "" {
		roomKey = req.Direct
	}
	if roomKey == "" {
		roomKey = label
	}
	r.store.addAnchor(Anchor{
		Platform: req.Platform, Room: roomKey, UName: label,
		Quality: quality, Qn: req.Qn, Time: time.Now().UnixMilli(),
	})
	r.set(func(s *Status) {
		s.Running = false
		if autoEnded {
			s.Status = "直播已结束 · 自动保存 · " + finalName
		} else {
			s.Status = "录制完成 · " + finalName
		}
		s.Path = finalPath
	})
}
