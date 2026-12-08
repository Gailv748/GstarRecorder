package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

/* 五平台统一取流：B站 / 抖音 / 快手 / 斗鱼 / 虎牙。
 * 能自动取流的走官方/网页接口；抖音与斗鱼因浏览器签名校验，
 * 采用「粘贴 FLV / m3u8 流地址直录」兜底，拿到的仍是主播推流原画质。
 */

const desktopUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
const mobileUA = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1"

var httpClient = &http.Client{
	Timeout: 20 * time.Second,
	Transport: &http.Transport{
		MaxIdleConns:          32,
		MaxIdleConnsPerHost:   8,
		IdleConnTimeout:       60 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ResponseHeaderTimeout: 15 * time.Second,
	},
}

type StreamInfo struct {
	URLs    []string `json:"urls"`
	Kind    string   `json:"kind"` // flv | hls
	Quality string   `json:"quality"`
	Codec   string   `json:"codec"`
	Referer string   `json:"referer"`
	Cookie  string   `json:"cookie"`
	UA      string   `json:"ua"`
}

type RoomInfo struct {
	Platform string      `json:"platform"`
	Room     string      `json:"room"`
	UName    string      `json:"uname"`
	Title    string      `json:"title"`
	Live     bool        `json:"live"`
	Quality  string      `json:"quality"`
	Note     string      `json:"note"`
	Stream   *StreamInfo `json:"stream"`
}

func (r *RoomInfo) label() string {
	if r.UName != "" {
		return r.UName
	}
	if r.Room != "" {
		if strings.HasPrefix(r.Room, "http") {
			if u, e := url.Parse(r.Room); e == nil {
				seg := strings.Trim(u.Path, "/")
				if i := strings.LastIndex(seg, "/"); i >= 0 {
					seg = seg[i+1:]
				}
				if seg != "" && len(seg) < 24 {
					return platformName(r.Platform) + "·" + seg
				}
			}
			return platformName(r.Platform) + "直播"
		}
		return "房间" + r.Room
	}
	return platformName(r.Platform)
}

func platformName(p string) string {
	switch p {
	case "bili":
		return "B站"
	case "douyin":
		return "抖音"
	case "kuaishou":
		return "快手"
	case "douyu":
		return "斗鱼"
	case "huya":
		return "虎牙"
	}
	return "直播"
}

func doHTTP(method, rawURL, referer, cookie, ua, body string) ([]byte, error) {
	if ua == "" {
		ua = desktopUA
	}
	var reader io.Reader
	if body != "" {
		reader = strings.NewReader(body)
	}
	req, err := http.NewRequest(method, rawURL, reader)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", ua)
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Accept-Language", "zh-CN,zh;q=0.9")
	if referer != "" {
		req.Header.Set("Referer", referer)
	}
	if cookie != "" {
		req.Header.Set("Cookie", cookie)
	}
	if body != "" {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	resp, err := httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 8*1024*1024))
}

func httpGet(rawURL, referer, cookie, ua string) ([]byte, error) {
	return doHTTP("GET", rawURL, referer, cookie, ua, "")
}

func httpJSON(rawURL, referer, cookie string, out interface{}) error {
	b, err := httpGet(rawURL, referer, cookie, desktopUA)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, out)
}

var reDigits = regexp.MustCompile(`\d{3,12}`)
var reBandwidth = regexp.MustCompile(`BANDWIDTH=(\d+)`)
var reStreamInf = regexp.MustCompile(`^#EXT-X-STREAM-INF:`)

func parseRoomID(input string) string {
	s := strings.TrimSpace(input)
	if m := reDigits.FindString(s); m != "" {
		return m
	}
	return ""
}

func jsonUnescape(s string) string {
	s = strings.NewReplacer(
		`\u002F`, "/", `\/`, "/", `\u0026`, "&", `\u003D`, "=",
		`\u003F`, "?", `\u0025`, "%", `\u002B`, "+", `\u003A`, ":",
	).Replace(s)
	return html.UnescapeString(s)
}

var jsonKeyRegexCache sync.Map // key -> *regexp.Regexp，避免每次解析页面都重新编译

func grabJSONString(s, key string) string {
	var re *regexp.Regexp
	if v, ok := jsonKeyRegexCache.Load(key); ok {
		re = v.(*regexp.Regexp)
	} else {
		re = regexp.MustCompile(`"` + regexp.QuoteMeta(key) + `"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)"`)
		jsonKeyRegexCache.Store(key, re)
	}
	m := re.FindStringSubmatch(s)
	if m == nil {
		return ""
	}
	return jsonUnescape(m[1])
}

func isStreamURL(s string) bool {
	s = strings.ToLower(strings.TrimSpace(s))
	if !strings.HasPrefix(s, "http://") && !strings.HasPrefix(s, "https://") {
		return false
	}
	return strings.Contains(s, ".flv") || strings.Contains(s, ".m3u8") ||
		strings.Contains(s, "pull.yximgs.com") || strings.Contains(s, "flv.huya.com") ||
		strings.Contains(s, "hls.huya.com") || strings.Contains(s, "/live/")
}

func streamKind(u string) string {
	if strings.Contains(strings.ToLower(u), ".m3u8") {
		return "hls"
	}
	return "flv"
}

func directStream(direct, p string) *StreamInfo {
	return &StreamInfo{
		URLs:    []string{strings.TrimSpace(direct)},
		Kind:    streamKind(direct),
		Quality: "源流原画",
		Codec:   "avc",
		Referer: platformReferer(p),
		UA:      desktopUA,
	}
}

func platformReferer(p string) string {
	switch p {
	case "bili":
		return "https://live.bilibili.com/"
	case "douyin":
		return "https://live.douyin.com/"
	case "kuaishou":
		return "https://live.kuaishou.com/"
	case "douyu":
		return "https://www.douyu.com/"
	case "huya":
		return "https://www.huya.com/"
	}
	return ""
}

// ResolveRoom 解析房间，返回元数据 + 可直录的流地址。
func ResolveRoom(p, input, direct, cookie string, qn int) (*RoomInfo, error) {
	if qn <= 0 {
		qn = 10000
	}
	input = strings.TrimSpace(input)
	direct = strings.TrimSpace(direct)
	if input == "" && direct == "" {
		return nil, errors.New("请输入房间号 / 直播间链接或粘贴流地址")
	}
	if !knownPlatform(p) {
		return nil, errors.New("未知平台")
	}
	if isStreamURL(direct) {
		r := metaOnly(p, input, cookie)
		r.Stream = directStream(direct, p)
		if cookie != "" {
			r.Stream.Cookie = cookie
		}
		r.Note = "流地址直录 · 原始画质"
		return r, nil
	}
	if isStreamURL(input) && direct == "" {
		r := metaOnly(p, "", cookie)
		r.Stream = directStream(input, p)
		r.Note = "流地址直录 · 原始画质"
		return r, nil
	}
	switch p {
	case "bili":
		return resolveBili(input, cookie, qn)
	case "kuaishou":
		return resolveKuaishou(input, cookie)
	case "huya":
		return resolveHuya(input, cookie)
	case "douyu":
		return resolveDouyu(input, cookie)
	case "douyin":
		return resolveDouyin(input, cookie)
	}
	return nil, errors.New("未支持的平台")
}

func knownPlatform(p string) bool {
	switch p {
	case "bili", "douyin", "kuaishou", "douyu", "huya":
		return true
	}
	return false
}

// LiveStatus 查询直播间是否仍在开播。
// 返回值 live=是否开播；known=false 表示该平台无法可靠查询（抖音/斗鱼/粘贴流地址），
// 调用方应改用「长时间无新数据」判定，避免误停正常直播。
func LiveStatus(p, input, direct, cookie string) (live, known bool) {
	// 粘贴流地址直录：没有房间上下文，无法查询平台状态
	if isStreamURL(direct) || isStreamURL(input) {
		return false, false
	}
	switch p {
	case "bili":
		rid := parseRoomID(input)
		if rid == "" {
			return false, false
		}
		var d struct {
			Code int `json:"code"`
			Data struct {
				LiveStatus int `json:"live_status"`
			} `json:"data"`
		}
		api := "https://api.live.bilibili.com/room/v1/Room/room_init?id=" + rid
		if err := httpJSON(api, "https://live.bilibili.com/", cookie, &d); err == nil && d.Code == 0 {
			return d.Data.LiveStatus == 1, true
		}
	case "douyu":
		rid := parseRoomID(input)
		if rid == "" {
			return false, false
		}
		var d struct {
			Error int `json:"error"`
			Data  struct {
				RoomStatus string `json:"room_status"`
			} `json:"data"`
		}
		api := "https://open.douyucdn.cn/api/RoomApi/room/" + rid
		if err := httpJSON(api, "https://www.douyu.com/", "", &d); err == nil && d.Error == 0 {
			return d.Data.RoomStatus == "1", true
		}
	case "huya":
		rid := parseRoomID(input)
		if rid == "" {
			return false, false
		}
		b, err := httpGet("https://m.huya.com/"+rid, "https://www.huya.com/", cookie, mobileUA)
		if err == nil {
			s := jsonUnescape(string(b))
			return strings.Contains(s, `"sStreamName":"`) || strings.Contains(s, `"liveLineUrl":"`), true
		}
	case "kuaishou":
		if strings.TrimSpace(input) == "" {
			return false, false
		}
		b, err := httpGet(kuaishouPageURL(input), "https://live.kuaishou.com/", cookie, desktopUA)
		if err == nil {
			s := jsonUnescape(string(b))
			return len(reKsFlv.FindAllStringSubmatch(s, -1)) > 0, true
		}
	}
	return false, false
}

func metaOnly(p, input, cookie string) *RoomInfo {
	r := &RoomInfo{Platform: p, Room: parseRoomID(input)}
	switch p {
	case "bili":
		if rid := r.Room; rid != "" {
			fillBiliMeta(r, rid, cookie)
		}
	case "douyu":
		if rid := r.Room; rid != "" {
			fillDouyuMeta(r, rid)
		}
	case "huya":
		if rid := r.Room; rid != "" {
			fillHuyaMeta(r, rid, cookie)
		}
	case "kuaishou":
		if rid := r.Room; rid != "" {
			fillKuaishouMeta(r, rid, cookie)
		}
	case "douyin":
		r.Live = true
	}
	return r
}

/* ---------------- B站 ---------------- */

type biliPlayResp struct {
	Code int `json:"code"`
	Data struct {
		PlayurlInfo struct {
			Playurl struct {
				Stream []struct {
					ProtocolName string `json:"protocol_name"`
					Format       []struct {
						FormatName string `json:"format_name"`
						Codec      []struct {
							CodecName string `json:"codec_name"`
							CurrentQn int    `json:"current_qn"`
							BaseURL   string `json:"base_url"`
							URLInfo   []struct {
								Host  string `json:"host"`
								Extra string `json:"extra"`
							} `json:"url_info"`
						} `json:"codec"`
					} `json:"format"`
				} `json:"stream"`
			} `json:"playurl"`
		} `json:"playurl_info"`
	} `json:"data"`
}

func fillBiliMeta(r *RoomInfo, rid, cookie string) {
	var init struct {
		Code int `json:"code"`
		Data struct {
			RoomID     int64 `json:"room_id"`
			LiveStatus int   `json:"live_status"`
		} `json:"data"`
	}
	if err := httpJSON("https://api.live.bilibili.com/room/v1/Room/room_init?id="+rid,
		"https://live.bilibili.com/", cookie, &init); err == nil && init.Code == 0 {
		r.Live = init.Data.LiveStatus == 1
		if init.Data.RoomID > 0 {
			r.Room = strconv.FormatInt(init.Data.RoomID, 10)
		}
	}
	var gi struct {
		Code int `json:"code"`
		Data struct {
			Title string `json:"title"`
		} `json:"data"`
	}
	if err := httpJSON("https://api.live.bilibili.com/room/v1/Room/get_info?room_id="+r.Room,
		"https://live.bilibili.com/", cookie, &gi); err == nil {
		r.Title = gi.Data.Title
	}
	var an struct {
		Code int `json:"code"`
		Data struct {
			Info struct {
				Uname string `json:"uname"`
			} `json:"info"`
		} `json:"data"`
	}
	if err := httpJSON("https://api.live.bilibili.com/live_user/v1/UserInfo/get_anchor_in_room?roomid="+r.Room,
		"https://live.bilibili.com/", cookie, &an); err == nil {
		r.UName = an.Data.Info.Uname
	}
}

func resolveBili(input, cookie string, qn int) (*RoomInfo, error) {
	rid := parseRoomID(input)
	if rid == "" {
		return nil, errors.New("请输入 B站 房间号或直播间链接")
	}
	r := &RoomInfo{Platform: "bili", Room: rid}
	fillBiliMeta(r, rid, cookie)
	api := "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
		"?room_id=" + url.QueryEscape(r.Room) +
		"&protocol=0&format=0&codec=0&qn=" + strconv.Itoa(qn) +
		"&platform=web&ptype=8&dolby=5&panorama=1"
	var pr biliPlayResp
	if err := httpJSON(api, "https://live.bilibili.com/"+r.Room, cookie, &pr); err != nil {
		return nil, fmt.Errorf("取流失败：%v", err)
	}
	if pr.Code != 0 {
		// 备用旧接口
		var legacy struct {
			Code int `json:"code"`
			Data struct {
				Durl []struct {
					URL string `json:"url"`
				} `json:"durl"`
			} `json:"data"`
		}
		if err := httpJSON("https://api.live.bilibili.com/room/v1/Room/playUrl?cid="+r.Room+"&qn="+strconv.Itoa(qn)+"&platform=web",
			"https://live.bilibili.com/", cookie, &legacy); err == nil && legacy.Code == 0 && len(legacy.Data.Durl) > 0 {
			var urls []string
			for _, d := range legacy.Data.Durl {
				urls = append(urls, d.URL)
			}
			r.Stream = &StreamInfo{URLs: urls, Kind: "flv", Quality: "原画", Codec: "avc",
				Referer: "https://live.bilibili.com/", Cookie: cookie, UA: desktopUA}
			r.Quality = "原画"
			return r, nil
		}
		return nil, fmt.Errorf("B站 接口返回 code=%d（未开播或需要登录态）", pr.Code)
	}
	var urls []string
	actualQn := 0
	for _, st := range pr.Data.PlayurlInfo.Playurl.Stream {
		for _, f := range st.Format {
			for _, c := range f.Codec {
				if !strings.EqualFold(c.CodecName, "avc") && c.CodecName != "" {
					continue
				}
				if c.CurrentQn > actualQn {
					actualQn = c.CurrentQn
				}
				for _, u := range c.URLInfo {
					if u.Host == "" || c.BaseURL == "" {
						continue
					}
					full := u.Host + c.BaseURL
					if u.Extra != "" {
						if strings.HasSuffix(full, "?") || strings.HasSuffix(full, "&") {
							full += u.Extra
						} else if strings.Contains(full, "?") {
							full += "&" + u.Extra
						} else {
							full += "?" + u.Extra
						}
					}
					urls = append(urls, full)
				}
			}
		}
	}
	if len(urls) == 0 {
		return nil, errors.New("未获取到 B站 流地址（可能需要登录或当前未开播）")
	}
	r.Quality = qnDesc(actualQn)
	r.Stream = &StreamInfo{URLs: dedup(urls), Kind: "flv", Quality: qnDesc(actualQn) + " · qn" + strconv.Itoa(actualQn),
		Codec: "avc", Referer: "https://live.bilibili.com/", Cookie: cookie, UA: desktopUA}
	return r, nil
}

func qnDesc(qn int) string {
	switch {
	case qn >= 10000:
		return "原画"
	case qn >= 400:
		return "蓝光"
	case qn >= 250:
		return "超清"
	case qn >= 150:
		return "高清"
	default:
		return "流畅"
	}
}

func dedup(in []string) []string {
	seen := make(map[string]bool, len(in))
	out := make([]string, 0, len(in))
	for _, s := range in {
		if s != "" && !seen[s] {
			seen[s] = true
			out = append(out, s)
		}
	}
	return out
}

/* ---------------- 快手 ---------------- */

var reKsFlv = regexp.MustCompile(`"url"\s*:\s*"(https?://[^"\\]+\.flv[^"\\]*)"`)
var reTitle = regexp.MustCompile(`<title>([^<]+)</title>`)

func ksQualityRank(u string) int {
	tags := []string{"Ultra2k", "Ultra", "Fhd", "Hd", "Sd", "Ld"}
	for i, t := range tags {
		if strings.Contains(u, t) {
			return 10 - i
		}
	}
	return 0
}

func kuaishouPageURL(input string) string {
	s := strings.TrimSpace(input)
	if strings.HasPrefix(s, "http") {
		return s
	}
	id := strings.TrimPrefix(s, "u/")
	if id == "" {
		return "https://live.kuaishou.com/"
	}
	return "https://live.kuaishou.com/u/" + id
}

func fillKuaishouMeta(r *RoomInfo, rid, cookie string) {
	page := kuaishouPageURL(rid)
	b, err := httpGet(page, "https://live.kuaishou.com/", cookie, desktopUA)
	if err != nil {
		return
	}
	s := jsonUnescape(string(b))
	if t := reTitle.FindStringSubmatch(s); t != nil {
		r.Title = strings.TrimSpace(t[1])
	}
	for _, k := range []string{"userName", "user_name", "authorName", "nickname"} {
		if v := grabJSONString(s, k); v != "" {
			r.UName = v
			break
		}
	}
}

func resolveKuaishou(input, cookie string) (*RoomInfo, error) {
	page := kuaishouPageURL(input)
	b, err := httpGet(page, "https://live.kuaishou.com/", cookie, desktopUA)
	if err != nil {
		return nil, fmt.Errorf("快手页面打开失败：%v", err)
	}
	s := jsonUnescape(string(b))
	r := &RoomInfo{Platform: "kuaishou", Room: input, Live: true}
	if t := reTitle.FindStringSubmatch(s); t != nil {
		r.Title = strings.TrimSpace(t[1])
	}
	for _, k := range []string{"userName", "user_name", "authorName", "nickname"} {
		if v := grabJSONString(s, k); v != "" {
			r.UName = v
			break
		}
	}
	matches := reKsFlv.FindAllStringSubmatch(s, -1)
	var cands []string
	for _, m := range matches {
		if u := m[1]; strings.HasPrefix(u, "http") {
			cands = append(cands, u)
		}
	}
	cands = dedup(cands)
	if len(cands) == 0 {
		return nil, errors.New("快手未内嵌流地址（直播间可能未开播），请在「流地址直录」粘贴 .flv / .m3u8")
	}
	sort.SliceStable(cands, func(i, j int) bool {
		return ksQualityRank(cands[i]) > ksQualityRank(cands[j])
	})
	// 主地址 + 最多 2 个备选（不同 CDN / 不同档位），断线时自动切换
	var urls []string
	for _, u := range cands {
		urls = append(urls, u)
		if len(urls) >= 3 {
			break
		}
	}
	q := "原画"
	if strings.Contains(urls[0], "Ultra2k") {
		q = "超清 2K+"
	} else if strings.Contains(urls[0], "Fhd") {
		q = "蓝光 1080P"
	}
	r.Quality = q
	r.Stream = &StreamInfo{URLs: urls, Kind: "flv", Quality: q + " · 最高档位",
		Codec: "avc", Referer: "https://live.kuaishou.com/", Cookie: cookie, UA: desktopUA}
	return r, nil
}

/* ---------------- 虎牙 ---------------- */

func fillHuyaMeta(r *RoomInfo, rid, cookie string) {
	b, err := httpGet("https://m.huya.com/"+rid, "https://www.huya.com/", cookie, mobileUA)
	if err != nil {
		return
	}
	s := jsonUnescape(string(b))
	r.UName = grabJSONString(s, "sNick")
	r.Title = grabJSONString(s, "sIntroduction")
	if r.Title == "" {
		r.Title = grabJSONString(s, "sRoomName")
	}
	r.Live = strings.Contains(s, `"liveLineUrl":"`) || strings.Contains(s, `"sStreamName":"`)
}

var reHuyaFlvHost = regexp.MustCompile(`https?://[a-z0-9.\-]*flv\.huya\.com`)

func resolveHuya(input, cookie string) (*RoomInfo, error) {
	rid := parseRoomID(input)
	if rid == "" {
		return nil, errors.New("请输入虎牙房间号或直播间链接")
	}
	b, err := httpGet("https://m.huya.com/"+rid, "https://www.huya.com/", cookie, mobileUA)
	if err != nil {
		return nil, fmt.Errorf("虎牙页面打开失败：%v", err)
	}
	s := jsonUnescape(string(b))
	r := &RoomInfo{Platform: "huya", Room: rid, UName: grabJSONString(s, "sNick"),
		Title: grabJSONString(s, "sIntroduction")}
	if r.Title == "" {
		r.Title = grabJSONString(s, "sRoomName")
	}
	stream := grabJSONString(s, "sStreamName")
	anti := grabJSONString(s, "sFlvAntiCode")
	suffix := grabJSONString(s, "sFlvUrlSuffix")
	if suffix == "" {
		suffix = "flv"
	}

	// 优先 HTTP-FLV：HLS 子列表由 CDN 调度域名下发，部分网络会 403；
	// FLV 线路可直接在多路 CDN 间逐个重试，且 FLV→MP4 链路最稳。
	hosts := dedup(reHuyaFlvHost.FindAllString(s, -1))
	sort.SliceStable(hosts, func(i, j int) bool {
		return strings.Contains(hosts[i], "tx.flv.huya.com") && !strings.Contains(hosts[j], "tx.flv.huya.com")
	})
	var urls []string
	for _, h := range hosts {
		if stream == "" {
			break
		}
		h = strings.Replace(h, "http://", "https://", 1)
		u := h + "/src/" + stream + "." + suffix
		if anti != "" {
			u += "?" + anti
		}
		urls = append(urls, u)
	}
	// 由 liveLineUrl 推导一条公网 FLV（.hls.huya.com → .flv.huya.com）
	var hlsURL string
	if ll := grabJSONString(s, "liveLineUrl"); ll != "" {
		if raw, e := base64.StdEncoding.DecodeString(ll + strings.Repeat("=", (4-len(ll)%4)%4)); e == nil {
			u := strings.TrimSpace(string(raw))
			if strings.HasPrefix(u, "//") {
				u = "https:" + u
			} else if strings.HasPrefix(u, "http://") {
				u = "https://" + strings.TrimPrefix(u, "http://")
			}
			if strings.HasPrefix(u, "http") {
				hlsURL = u
				flv := strings.Replace(strings.Replace(u, ".hls.huya.com", ".flv.huya.com", 1), ".m3u8", ".flv", 1)
				if flv != u {
					urls = append(urls, flv)
				}
			}
		}
	}
	urls = dedup(urls)
	kind := "flv"
	if len(urls) == 0 && hlsURL != "" {
		// 兜底：实在没 FLV 才回退 HLS
		urls, kind = []string{hlsURL}, "hls"
	}
	r.Live = len(urls) > 0
	if len(urls) == 0 {
		return nil, errors.New("虎牙当前未开播或未返回流地址，可在「流地址直录」粘贴 .flv / .m3u8")
	}
	r.Quality = grabJSONString(s, "sDisplayName")
	if r.Quality == "" {
		r.Quality = "原画"
	}
	r.Stream = &StreamInfo{URLs: urls, Kind: kind, Quality: r.Quality + " · 最高档位",
		Codec: "avc", Referer: "https://www.huya.com/", Cookie: cookie, UA: mobileUA}
	return r, nil
}

/* ---------------- 斗鱼 ---------------- */

func fillDouyuMeta(r *RoomInfo, rid string) {
	var d struct {
		Error int `json:"error"`
		Data  struct {
			RoomName   string `json:"room_name"`
			OwnerName  string `json:"owner_name"`
			RoomStatus string `json:"room_status"`
		} `json:"data"`
	}
	if err := httpJSON("https://open.douyucdn.cn/api/RoomApi/room/"+rid,
		"https://www.douyu.com/", "", &d); err == nil && d.Error == 0 {
		r.UName = d.Data.OwnerName
		r.Title = d.Data.RoomName
		r.Live = d.Data.RoomStatus == "1"
	}
}

func resolveDouyu(input, cookie string) (*RoomInfo, error) {
	rid := parseRoomID(input)
	r := &RoomInfo{Platform: "douyu", Room: rid}
	if rid != "" {
		fillDouyuMeta(r, rid)
	}
	// 斗鱼 H5 取流需要浏览器端 JS 签名（a_bogus/ub98484234），服务端无法稳定复现。
	// 尝试一次官方 H5 接口，失败时明确引导粘贴流地址，避免给用户假的「自动取流」。
	if rid != "" {
		tt := strconv.FormatInt(time.Now().Unix(), 10)
		body := "v=2501&did=10000000000000000000000000001501&tt=" + tt + "&sign="
		if b, err := doHTTP("POST", "https://www.douyu.com/lapi/live/getH5Play/"+rid,
			"https://www.douyu.com/"+rid, cookie, desktopUA, body); err == nil {
			var pr struct {
				Error int `json:"error"`
				Data  struct {
					RtmpLive string `json:"rtmp_live"`
					RtmpURL  string `json:"rtmp_url"`
					HlsLink  string `json:"hls_link"`
				} `json:"data"`
			}
			if json.Unmarshal(b, &pr) == nil && pr.Error == 0 {
				u := pr.Data.HlsLink
				if u == "" && pr.Data.RtmpURL != "" && pr.Data.RtmpLive != "" {
					// RTMP 地址无法用 HTTP 直录，仅作提示
					r.Note = "已取到推流信息，但为 RTMP 协议；请粘贴 HTTP-FLV / m3u8 地址"
				}
				if u != "" {
					r.Stream = &StreamInfo{URLs: []string{u}, Kind: "hls", Quality: "原画",
						Codec: "avc", Referer: "https://www.douyu.com/", Cookie: cookie, UA: desktopUA}
					return r, nil
				}
			}
		}
	}
	if r.Note == "" {
		r.Note = "斗鱼有浏览器签名校验，请在「流地址直录」粘贴浏览器 F12 复制的 .flv / .m3u8 地址（原画质）"
	}
	return r, errors.New("斗鱼需粘贴流地址直录：浏览器 F12 → Network → 过滤 flv/m3u8 → 复制地址")
}

/* ---------------- 抖音 ---------------- */

func resolveDouyin(input, cookie string) (*RoomInfo, error) {
	r := &RoomInfo{Platform: "douyin", Room: parseRoomID(input), Live: true}
	r.Note = "抖音有 a_bogus 签名校验，请在「流地址直录」粘贴浏览器 F12 复制的 .flv / .m3u8 地址（原画质）"
	return r, errors.New("抖音需粘贴流地址直录：浏览器 F12 → Network → 过滤 flv/m3u8 → 复制地址")
}

/* ---------------- HLS 工具 ---------------- */

func absURL(base, ref string) string {
	ref = strings.TrimSpace(ref)
	if ref == "" || strings.HasPrefix(ref, "#") {
		return ""
	}
	if strings.HasPrefix(ref, "http://") || strings.HasPrefix(ref, "https://") {
		return ref
	}
	bu, err := url.Parse(base)
	if err != nil {
		return ""
	}
	ru, err := url.Parse(ref)
	if err != nil {
		return ""
	}
	return bu.ResolveReference(ru).String()
}

// pickVariant 从 master m3u8 里选 BANDWIDTH 最高的子列表，保证「最高画质」。
func pickVariant(text, base string) string {
	lines := strings.Split(strings.ReplaceAll(text, "\r\n", "\n"), "\n")
	best, bestBw := "", int64(-1)
	for i, ln := range lines {
		ln = strings.TrimSpace(ln)
		if !reStreamInf.MatchString(ln) {
			continue
		}
		bw := int64(0)
		if m := reBandwidth.FindStringSubmatch(ln); m != nil {
			bw, _ = strconv.ParseInt(m[1], 10, 64)
		}
		if bw < bestBw {
			continue
		}
		for j := i + 1; j < len(lines) && j <= i+3; j++ {
			u := absURL(base, lines[j])
			if u != "" {
				best, bestBw = u, bw
				break
			}
		}
	}
	return best
}
