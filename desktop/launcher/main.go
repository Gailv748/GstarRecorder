// Gstar录屏 原生窗口启动器：只负责找到内置 JRE 并启动 GstarUI.jar。
// 录制内核由 Java 窗口自行启动，因此全程不出现浏览器、也不出现控制台黑框。
package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"time"
)

func main() {
	home := findHome()
	java := findJava(home)
	if java == "" {
		showError("Gstar录屏", "未找到内置 Java 运行时。\n请重新解压完整压缩包后运行。\n\n目录："+home)
		os.Exit(1)
	}
	jar := filepath.Join(home, "GstarUI.jar")
	if _, err := os.Stat(jar); err != nil {
		showError("Gstar录屏", "未找到 GstarUI.jar。\n请重新解压完整压缩包后运行。\n\n目录："+home)
		os.Exit(1)
	}

	data := filepath.Join(home, "GstarData")
	// deb/rpm 等系统级安装包装到只读目录时，由启动脚本指定用户可写的数据目录。
	if d := os.Getenv("GSTAR_DATA"); d != "" {
		data = d
	}
	_ = os.MkdirAll(data, 0755)
	logFile, _ := os.OpenFile(filepath.Join(data, "ui.log"),
		os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)

	args := make([]string, 0, 4)
	if runtime.GOOS == "darwin" {
		args = append(args, "-Xdock:name=Gstar录屏")
	}
	args = append(args, "-jar", jar)

	cmd := exec.Command(java, args...)
	cmd.Dir = home
	if logFile != nil {
		cmd.Stdout = logFile
		cmd.Stderr = logFile
		defer logFile.Close()
	}
	if err := cmd.Run(); err != nil {
		if logFile != nil {
			fmt.Fprintf(logFile, "[%s] 界面退出异常: %v\n", time.Now().Format("2006-01-02 15:04:05"), err)
		}
		showError("Gstar录屏", "界面启动失败："+err.Error())
		os.Exit(1)
	}
}

// 从可执行文件所在目录向上（并兼顾 macOS .app 的 Resources 目录）找含 jar 的根目录
func findHome() string {
	exe, err := os.Executable()
	if err != nil {
		return "."
	}
	d := filepath.Dir(exe)
	for i := 0; i < 6; i++ {
		cands := []string{
			d,
			filepath.Join(d, "..", "Resources"),
			filepath.Join(d, "Resources"),
		}
		for _, c := range cands {
			if _, e := os.Stat(filepath.Join(c, "GstarUI.jar")); e == nil {
				return c
			}
		}
		p := filepath.Dir(d)
		if p == d {
			break
		}
		d = p
	}
	return filepath.Dir(exe)
}

func findJava(home string) string {
	var c []string
	if runtime.GOOS == "windows" {
		c = []string{
			filepath.Join(home, "runtime", "bin", "javaw.exe"),
			filepath.Join(home, "runtime", "bin", "java.exe"),
		}
	} else {
		// macOS 通用版同时内置两套运行时，按当前切片架构选择
		c = []string{
			filepath.Join(home, "runtime_"+runtime.GOARCH, "bin", "java"),
			filepath.Join(home, "runtime", "bin", "java"),
			filepath.Join(home, "runtime", "Contents", "Home", "bin", "java"),
		}
	}
	for _, p := range c {
		if st, e := os.Stat(p); e == nil && !st.IsDir() {
			return p
		}
	}
	return ""
}
