// SPDX-License-Identifier: GPL-3.0-only
package main

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
*/
import "C"

import (
	"syscall"

	"github.com/metacubex/mihomo/component/dialer"
)

// The core runs in a child process. VpnService.setUnderlyingNetworks alone
// does not route the child's sockets. Bind each unconnected outbound socket
// using the exact Network handle reported for this UID by ConnectivityManager.
func init() {
	dialer.DefaultSocketHook = func(_, _ string, socket syscall.RawConn) error {
		handle := activeNetwork.Load()
		if handle == offline {
			return syscall.ENETDOWN
		}
		if handle == 0 {
			return nil // Device without callback support. Keep the OS default.
		}
		var bindErr error
		err := socket.Control(func(fd uintptr) {
			if rc, errno := C.android_setsocknetwork(C.net_handle_t(handle), C.int(fd)); rc != 0 {
				bindErr = errno
			}
		})
		if err != nil {
			return err
		}
		return bindErr
	}
}
