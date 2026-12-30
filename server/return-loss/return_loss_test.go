// SPDX-License-Identifier: MIT
package quic

import (
	"bytes"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/quic-go/internal/monotime"
	"github.com/sagernet/quic-go/internal/protocol"
)

type recoveryWriter struct {
	rawConn
	addr    net.Addr
	packets [][]byte
}

func (w *recoveryWriter) WritePacket(data []byte, addr net.Addr, _ []byte, _ uint16, _ protocol.ECN) (int, error) {
	w.addr = addr
	w.packets = append(w.packets, bytes.Clone(data))
	return len(data), nil
}

func TestRecoveryRequiresEvidenceAndExpires(t *testing.T) {
	var state repairSignal
	now := monotime.Now()
	state.timeout(now)
	state.timeout(now.Add(time.Second))
	if state.target() != nil || state.until != 0 {
		t.Fatal("no validated peer")
	}
	conn := &sconn{}
	peer := &remoteAddrInfo{addr: &net.UDPAddr{Port: 1234}}
	conn.remoteAddrInfo.Store(peer)
	state.initialFlight(conn, now)
	if state.target() != peer {
		t.Fatal("verified first flight")
	}
	state.validated(conn, 100*time.Millisecond, now)
	if state.target() != nil {
		t.Fatal("healthy path")
	}
	state.timeout(now)
	state.timeout(now.Add(50 * time.Millisecond))
	if state.target() != nil {
		t.Fatal("probes from a single timeout")
	}
	state.timeout(now.Add(7 * time.Second))
	if state.target() != nil {
		t.Fatal("independent single timeouts")
	}
	state.timeout(now.Add(8 * time.Second))
	if state.target() != peer {
		t.Fatal("loss was ignored")
	}
	state.until = now.Add(-time.Second)
	if state.target() != nil {
		t.Fatal("assistance must expire")
	}
	state = repairSignal{}
	state.validated(conn, time.Second, now)
	if state.target() != peer {
		t.Fatal("slow handshake")
	}
}

func TestRecoveryCopySafety(t *testing.T) {
	writer := new(recoveryWriter)
	conn := &sconn{rawConn: writer}
	info := &remoteAddrInfo{addr: &net.UDPAddr{Port: 1234}}
	conn.remoteAddrInfo.Store(info)
	var copies pacedCopies
	defer copies.stop()
	for _, size := range []int{0, 20, 63, 6145} {
		copies.add(queueEntry{peer: info, buf: &packetBuffer{Data: make([]byte, size)}})
	}
	copies.add(queueEntry{buf: &packetBuffer{Data: make([]byte, 80)}})
	if len(copies.items) != 0 || copies.tick != nil {
		t.Fatal("ineligible packet queued")
	}
	buf := &packetBuffer{Data: bytes.Repeat([]byte{8}, 1200)}
	packet := queueEntry{peer: info, buf: buf}
	copies.add(packet)
	buf.Data[0] = 3
	for i := 0; i < extraCopies; i++ {
		if len(copies.items) != 1 {
			t.Fatal("unexpected pending count")
		}
		copies.items[0].due = time.Now().Add(-time.Millisecond)
		copies.flush(conn, false)
	}
	if writer.addr != info.addr || len(writer.packets) != extraCopies || len(copies.items) != 0 || copies.tick != nil {
		t.Fatal("copy count or endpoint")
	}
	for _, p := range writer.packets {
		if !bytes.Equal(p, bytes.Repeat([]byte{8}, 1200)) {
			t.Fatal("released packet was reused")
		}
	}
	copies.add(packet)
	copies.items[0].due = time.Now().Add(-time.Millisecond)
	copies.flush(conn, true)
	if len(copies.items) > 0 || len(writer.packets) != extraCopies {
		t.Fatal("busy send queue")
	}
	for range 2 * maxOutstanding {
		copies.add(packet)
	}
	if len(copies.items) != maxOutstanding {
		t.Fatal("per-session queue limit")
	}
	conn.remoteAddrInfo.Store(&remoteAddrInfo{addr: &net.UDPAddr{Port: 4321}})
	for i := range copies.items {
		copies.items[i].due = time.Now().Add(-time.Millisecond)
	}
	copies.flush(conn, false)
	if len(copies.items) > 0 || len(writer.packets) != extraCopies {
		t.Fatal("unexpected transmission after migration")
	}
}

func TestRecoveryGlobalBudget(t *testing.T) {
	var b extraBudget
	now := time.Now()
	if b.take(now, 0) || b.take(now, -1) || b.take(now, 192<<10+1) {
		t.Fatal("invalid budget accepted")
	}
	if !b.take(now, 192<<10) || b.take(now, 1) || !b.take(now.Add(time.Second), 64) {
		t.Fatal("per-second cap")
	}
	b.total = 512 << 20
	if b.take(now.Add(time.Hour), 64) || !b.take(now.Add(24*time.Hour), 64) {
		t.Fatal("daily cap")
	}
	if n := (extraPacket{b: make([]byte, 2500), gso: 1200}).cost(); n != 2500+3*64 {
		t.Fatal("missed GSO segment overhead", n)
	}
	var concurrent extraBudget
	var jobs sync.WaitGroup
	for range 64 {
		jobs.Go(func() {
			for range 20 {
				concurrent.take(now, 1024)
			}
		})
	}
	jobs.Wait()
	if concurrent.total != 192<<10 {
		t.Fatal("concurrent budget", concurrent.total)
	}
}
