package main

import (
	_ "embed"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

//go:embed ui.html
var uiHTML []byte

const appVersion = "2.1.0"

var platformMeta = []map[string]interface{}{
	{"id": "bili", "name": "B站", "auto": true, "hint": "房间号 / 直播间链接，自动取原画；扫码或填 Cookie 解锁更高画质"},
	{"id": "douyin", "name": "抖音", "auto": false, "hint": "粘贴浏览器 F12 复制的 .flv / .m3u8 流地址直录（原画质）"},
	{"id": "kuaishou", "name": "快手", "auto": true, "hint": "直播间链接或主播 ID，自动选最高码率 FLV 线路"},
	{"id": "douyu", "name": "斗鱼", "auto": false, "hint": "显示主播信息；粘贴浏览器 F12 复制的 .flv / .m3u8 直录"},
	{"id": "huya", "name": "虎牙", "auto": true, "hint": "房间号 / 直播间链接，自动解出最高档 HLS 与备用 FLV"},
}

type Server struct {
	rec   *Recorder
	store *Store
}

func NewServer(r *Recorder, s *Store) *Server { return &Server{r, s} }

func writeJSON(w http.ResponseWriter, v interface{}) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(v)
}

func readJSON(r *http.Request, v interface{}) error {
	defer r.Body.Close()
	return json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(v)
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	p := r.URL.Path
	switch {
	case p == "/" || p == "/index.html":
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = w.Write(uiHTML)
	case p == "/api/meta":
		writeJSON(w, map[string]interface{}{
			"version": appVersion, "os": runtime.GOOS, "arch": runtime.GOARCH,
			"platforms": platformMeta,
		})
	case p == "/api/status":
		writeJSON(w, s.rec.Status())
	case p == "/api/config" && r.Method == "GET":
		c, files, anchors := s.store.Snapshot()
		writeJSON(w, map[string]interface{}{"config": c, "files": files, "anchors": anchors, "saveDir": c.SaveDir})
	case p == "/api/config" && r.Method == "POST":
		var in struct {
			SaveDir    *string `json:"saveDir"`
			MP4        *bool   `json:"mp4"`
			KeepSource *bool   `json:"keepSource"`
			Cookie     *string `json:"cookie"`
			Platform   *string `json:"platform"`
			Qn         *int    `json:"qn"`
		}
		if err := readJSON(r, &in); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		c := s.store.UpdateConfig(func(c *Config) {
			if in.SaveDir != nil {
				c.SaveDir = strings.TrimSpace(*in.SaveDir)
			}
			if in.MP4 != nil {
				c.MP4 = *in.MP4
			}
			if in.KeepSource != nil {
				c.KeepSource = *in.KeepSource
			}
			if in.Cookie != nil {
				c.Cookie = *in.Cookie
			}
			if in.Platform != nil && knownPlatform(*in.Platform) {
				c.Platform = *in.Platform
			}
			if in.Qn != nil && *in.Qn > 0 {
				c.Qn = *in.Qn
			}
		})
		writeJSON(w, map[string]interface{}{"ok": true, "config": c})
	case p == "/api/resolve" && r.Method == "POST":
		var in StartReq
		if err := readJSON(r, &in); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		if in.Qn <= 0 {
			c, _, _ := s.store.Snapshot()
			in.Qn = c.Qn
		}
		room, err := ResolveRoom(in.Platform, in.Input, in.Direct, in.Cookie, in.Qn)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error(), "room": room})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "room": room})
	case p == "/api/start" && r.Method == "POST":
		var in StartReq
		if err := readJSON(r, &in); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		if in.Cookie == "" {
			c, _, _ := s.store.Snapshot()
			in.Cookie = c.Cookie
		}
		if in.Qn == 0 {
			c, _, _ := s.store.Snapshot()
			in.Qn = c.Qn
		}
		if err := s.rec.Start(in); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "status": s.rec.Status()})
	case p == "/api/stop" && r.Method == "POST":
		s.rec.Stop()
		writeJSON(w, map[string]interface{}{"ok": true})
	case p == "/api/anchor/remove" && r.Method == "POST":
		var in struct {
			Platform string `json:"platform"`
			Room     string `json:"room"`
		}
		_ = readJSON(r, &in)
		s.store.removeAnchor(in.Platform, in.Room)
		writeJSON(w, map[string]interface{}{"ok": true})
	case p == "/api/reveal" && r.Method == "POST":
		c, _, _ := s.store.Snapshot()
		go openFolder(c.SaveDir)
		writeJSON(w, map[string]interface{}{"ok": true, "path": c.SaveDir})
	default:
		http.NotFound(w, r)
	}
}

func openBrowser(rawURL string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", rawURL)
	case "darwin":
		cmd = exec.Command("open", rawURL)
	default:
		for _, b := range []string{"xdg-open", "gio", "gnome-open", "kde-open"} {
			if _, err := exec.LookPath(b); err == nil {
				args := []string{rawURL}
				if b == "gio" {
					args = []string{"open", rawURL}
				}
				cmd = exec.Command(b, args...)
				break
			}
		}
	}
	if cmd != nil {
		_ = cmd.Start()
	}
}

func openFolder(dir string) {
	_ = os.MkdirAll(dir, 0755)
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("explorer", filepath.FromSlash(dir))
	case "darwin":
		cmd = exec.Command("open", dir)
	default:
		if _, err := exec.LookPath("xdg-open"); err == nil {
			cmd = exec.Command("xdg-open", dir)
		}
	}
	if cmd != nil {
		_ = cmd.Start()
	}
}

func main() {
	port := flag.Int("port", 17890, "本地服务端口")
	dir := flag.String("dir", "", "录制文件保存目录")
	noBrowser := flag.Bool("no-browser", false, "不自动打开浏览器")
	// GUI 启动器无法预知端口被占用后回退到哪个随机端口，内核把真实地址写进此文件供窗口读取
	portFile := flag.String("port-file", "", "把实际服务地址写入该文件（供原生窗口读取）")
	flag.Parse()

	// Windows 编译为 GUI 子系统时没有控制台，日志落盘便于排查
	if runtime.GOOS == "windows" {
		if f, err := os.OpenFile(filepath.Join(dataDir(), "gstar.log"),
			os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600); err == nil {
			log.SetOutput(f)
			defer f.Close()
		}
	}
	store := LoadStore(*dir)
	rec := NewRecorder(store)
	srv := NewServer(rec, store)

	addr := fmt.Sprintf("127.0.0.1:%d", *port)
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		ln, err = net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			log.Fatalf("无法启动本地服务：%v", err)
		}
	}
	url := "http://" + ln.Addr().String()
	if *portFile != "" {
		// 先写临时文件再原子改名，避免窗口读到半截内容
		tmp := *portFile + ".tmp"
		_ = os.MkdirAll(filepath.Dir(*portFile), 0755)
		if err := os.WriteFile(tmp, []byte(url), 0600); err == nil {
			_ = os.Rename(tmp, *portFile)
		}
	}
	c, _, _ := store.Snapshot()
	log.Printf("Gstar录屏 %s (%s/%s) 已启动：%s", appVersion, runtime.GOOS, runtime.GOARCH, url)
	log.Printf("保存目录：%s", c.SaveDir)
	fmt.Printf("Gstar录屏 %s 已启动\n界面地址：%s\n保存目录：%s\n（关闭此窗口即退出）\n",
		appVersion, url, c.SaveDir)
	if !*noBrowser {
		go func() {
			time.Sleep(300 * time.Millisecond)
			openBrowser(url)
		}()
	}
	server := &http.Server{
		Handler:           srv,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
	if err := server.Serve(ln); err != nil {
		log.Fatalf("服务退出：%v", err)
	}
}
