//go:build android && cgo

package main

/*
#include "mihomo_runtime.h"
*/
import "C"

import (
	"strings"
	"syscall"
	"unicode/utf16"
	"unsafe"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/log"
)

func init() {
	log.SetLevel(log.SILENT)
	// 运行中替换上游的全局钩子会与尚未退出的拨号协程竞争，停机时由 JNI 释放保护器。
	dialer.DefaultSocketHook = func(_, _ string, conn syscall.RawConn) error {
		return protectSocket(conn, func(fd int) bool { return C.mihomo_protect(C.int(fd)) != 0 })
	}
}

func main() {}

//export GoMihomoText
func GoMihomoText(data unsafe.Pointer, size C.int) *C.char {
	if data == nil || size <= 0 {
		return nil
	}
	text := string(utf16.Decode(unsafe.Slice((*uint16)(data), int(size))))
	if strings.IndexByte(text, 0) >= 0 {
		return nil
	}
	return C.CString(text)
}

func guardCode(result **C.char) {
	if recover() != nil {
		*result = C.CString("NATIVE_ERROR")
	}
}

func withConfig(home *C.char, yaml unsafe.Pointer, size C.int, run func(string, []byte) string) *C.char {
	if home == nil || yaml == nil || size <= 0 {
		return C.CString("INPUT_INVALID")
	}
	data := C.GoBytes(yaml, size)
	defer func() {
		for i := range data {
			data[i] = 0
		}
	}()
	return C.CString(run(C.GoString(home), data))
}

//export GoMihomoValidate
func GoMihomoValidate(home *C.char, yaml unsafe.Pointer, size C.int) (result *C.char) {
	defer guardCode(&result)
	return withConfig(home, yaml, size, func(path string, data []byte) string {
		_, code := readProfile(path, data)
		return code
	})
}

//export GoMihomoStart
func GoMihomoStart(home *C.char, yaml unsafe.Pointer, size, fd C.int) (result *C.char) {
	defer guardCode(&result)
	return withConfig(home, yaml, size, func(path string, data []byte) string {
		return startCore(path, data, int(fd))
	})
}

//export GoMihomoStop
func GoMihomoStop() {
	defer func() { _ = recover() }()
	stopCore()
}

//export GoMihomoSelect
func GoMihomoSelect(group, node *C.char) (result C.int) {
	defer func() { _ = recover() }()
	if selectNode(C.GoString(group), C.GoString(node)) {
		return 1
	}
	return 0
}

//export GoMihomoDelay
func GoMihomoDelay(node *C.char) (result C.int) {
	defer func() {
		if recover() != nil {
			result = -1
		}
	}()
	return C.int(delayNode(C.GoString(node)))
}

//export GoMihomoSpeed
func GoMihomoSpeed(node *C.char) (result C.int) {
	result = -1
	defer func() { _ = recover() }()
	return C.int(sampleNode(C.GoString(node)))
}

//export GoMihomoDns
func GoMihomoDns(video C.int) (result *C.char) {
	defer func() { _ = recover() }()
	return C.CString(diagnosticDNS(video != 0))
}

//export GoMihomoSelected
func GoMihomoSelected(size *C.int) (result unsafe.Pointer) {
	defer func() { _ = recover() }()
	data := utf16.Encode([]rune(selectedNodes()))
	*size = C.int(len(data))
	return C.CBytes(unsafe.Slice((*byte)(unsafe.Pointer(&data[0])), 2*len(data)))
}
