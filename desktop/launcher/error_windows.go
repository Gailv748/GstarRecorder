//go:build windows
// +build windows

package main

import (
	"syscall"
	"unsafe"
)

// Windows 版编译为 GUI 子系统（无控制台），错误必须用系统弹窗提示。
func showError(title, text string) {
	u32 := syscall.NewLazyDLL("user32.dll")
	mb := u32.NewProc("MessageBoxW")
	t, _ := syscall.UTF16PtrFromString(title)
	m, _ := syscall.UTF16PtrFromString(text)
	_, _, _ = mb.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), 0x10)
}
