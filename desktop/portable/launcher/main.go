// 千面 Persona Windows 绿色版启动器：用包内 Python 运行时启动 app/app.py，
// 数据目录固定为 exe 旁 data/（与轻量版格式兼容，整文件夹可移动）。
package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"unsafe"
)

func messageBox(title, text string) {
	user32 := syscall.NewLazyDLL("user32.dll")
	proc := user32.NewProc("MessageBoxW")
	t, _ := syscall.UTF16PtrFromString(title)
	m, _ := syscall.UTF16PtrFromString(text)
	proc.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), 0x10)
}

func main() {
	exe, err := os.Executable()
	if err != nil {
		messageBox("千面 Persona", "找不到程序位置："+err.Error())
		os.Exit(1)
	}
	root := filepath.Dir(exe)
	python := filepath.Join(root, "runtime", "pythonw.exe")
	app := filepath.Join(root, "app", "app.py")
	if _, err := os.Stat(python); err != nil {
		messageBox("千面 Persona", "包内 Python 运行时缺失（runtime\\pythonw.exe）。\n请确认已完整解压整个压缩包，不要只拷出 千面.exe 单独运行。")
		os.Exit(1)
	}
	if _, err := os.Stat(app); err != nil {
		messageBox("千面 Persona", "程序文件缺失（app\\app.py）。\n请确认已完整解压整个压缩包。")
		os.Exit(1)
	}
	data := filepath.Join(root, "data")
	_ = os.MkdirAll(data, 0o755)
	// -S 跳过 site 初始化；字节码缓存写 data/.pycache，
	// 首次启动编译后后续直接读缓存，启动更快。
	args := append([]string{"-S", "-X", "utf8", app}, os.Args[1:]...)
	cmd := exec.Command(python, args...)
	cmd.Dir = filepath.Join(root, "app")
	cmd.Env = append(os.Environ(),
		"FP_BROWSER_DATA="+data,
		"PYTHONPYCACHEPREFIX="+filepath.Join(data, ".pycache"),
	)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if err := cmd.Run(); err != nil {
		messageBox("千面 Persona", "启动失败："+err.Error()+"\n\n请确认本机已装 Chrome 或 Edge；仍失败请看包内 README-先看我.md。")
		os.Exit(1)
	}
}
