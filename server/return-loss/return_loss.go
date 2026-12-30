// SPDX-License-Identifier: MIT
// Opt-in server-side assistance for short bursts of downstream loss.
// No change to the QUIC wire protocol, timers, or authentication decisions.
package quic

import (
	"bytes"
	"crypto/tls"
	"os"
	"sync"
	"time"

	"github.com/sagernet/quic-go/internal/monotime"
	"github.com/sagernet/quic-go/internal/protocol"
)

var repairEnabled = os.Getenv("YUNDU_RETURN_RECOVERY") == "1"

func protectHTTP3(conf *tls.Config) bool {
	return repairEnabled && conf != nil && len(conf.NextProtos) == 1 && conf.NextProtos[0] == "h3"
}

const (
	burstDuration  = 9 * time.Second
	extraCopies    = 4
	tickInterval   = 20 * time.Millisecond
	maxOutstanding = 16
)

type repairSignal struct {
	peer        *remoteAddrInfo
	last, until monotime.Time
}

// The normal QUIC Retry token has already been verified by the server.
// Cover the initial flight. Stop on handshake completion for healthy paths.
func (l *repairSignal) initialFlight(conn sendConn, now monotime.Time) {
	if s, ok := conn.(*sconn); ok {
		l.peer = s.remoteAddrInfo.Load()
		l.until = now.Add(750 * time.Millisecond)
	}
}

// Bind the signal to the exact peer validated by the server handshake.
// Never transfer this privilege to another address after path migration.
func (l *repairSignal) validated(conn sendConn, elapsed time.Duration, now monotime.Time) {
	if s, ok := conn.(*sconn); ok {
		l.peer = s.remoteAddrInfo.Load()
		l.until = 0
		if elapsed >= 900*time.Millisecond {
			l.until = now.Add(burstDuration)
		}
	}
}

func (l *repairSignal) timeout(now monotime.Time) {
	if l.peer == nil {
		return
	}
	// A single timeout can emit two probes. Require two separate loss events.
	if l.last != 0 {
		d := now.Sub(l.last)
		if d < 125*time.Millisecond {
			return
		}
		if d < 6*time.Second {
			l.until = now.Add(burstDuration)
		}
	}
	l.last = now
}

func (l *repairSignal) target() *remoteAddrInfo {
	if l.peer == nil || l.until == 0 || monotime.Now() >= l.until {
		return nil
	}
	return l.peer
}

// Staged after successful sends. One timer per affected connection, with
// bounded queue and process-wide accounting. Only send when the primary queue is idle.
type extraPacket struct {
	b    []byte
	peer *remoteAddrInfo
	gso  uint16
	left int
	due  time.Time
}

// Account for headers on every segment of a batched UDP write.
func (e extraPacket) cost() int {
	n := len(e.b)
	segments := 1
	if e.gso > 0 {
		segments = (n + int(e.gso) - 1) / int(e.gso)
	}
	return n + segments*64
}

type pacedCopies struct {
	items []extraPacket
	timer *time.Timer
	tick  <-chan time.Time
}

func (p *pacedCopies) stop() {
	if p.timer != nil {
		p.timer.Stop()
	}
}

func (p *pacedCopies) start() {
	if p.timer == nil {
		p.timer = time.NewTimer(tickInterval)
	} else {
		p.timer.Reset(tickInterval)
	}
	p.tick = p.timer.C
}

func (p *pacedCopies) add(e queueEntry) {
	n := len(e.buf.Data)
	// Do not duplicate tiny ACK-only packets or large bulk GSO writes.
	if e.peer == nil || len(p.items) >= maxOutstanding || n < 64 || n > 6*1024 {
		return
	}
	if p.tick == nil {
		p.start()
	}
	p.items = append(p.items, extraPacket{
		b: bytes.Clone(e.buf.Data), peer: e.peer, gso: e.gsoSize,
		left: extraCopies, due: time.Now().Add(tickInterval),
	})
}

func (p *pacedCopies) flush(conn sendConn, busy bool) {
	p.tick = nil
	s, ok := conn.(*sconn)
	now := time.Now()
	more := p.items[:0]
	for _, e := range p.items {
		if !ok || busy || e.peer == nil || s.remoteAddrInfo.Load() != e.peer || now.Sub(e.due) > 150*time.Millisecond || (e.gso != 0 && s.gotGSOError) {
			continue
		}
		if !now.Before(e.due) {
			if !extraTraffic.take(now, e.cost()) {
				continue
			}
			// No independent writer goroutine. Use the pinned address, never the
			// current one if the path changed while this copy was pending.
			if err := s.writePacket(e.b, e.peer.addr, e.peer.oob, e.gso, protocol.ECNNon); err != nil {
				continue
			}
			e.left--
			e.due = now.Add(tickInterval)
		}
		if e.left > 0 {
			more = append(more, e)
		}
	}
	clear(p.items[len(more):])
	p.items = more
	if len(more) > 0 {
		p.start()
	}
}

type extraBudget struct {
	sync.Mutex
	sec, day      time.Time
	recent, total int
}

var extraTraffic extraBudget

func (b *extraBudget) take(now time.Time, n int) bool {
	b.Lock()
	defer b.Unlock()
	if now.Sub(b.sec) >= time.Second {
		b.sec = now
		b.recent = 0
	}
	if now.Sub(b.day) >= 24*time.Hour {
		b.day = now
		b.total = 0
	}
	if n <= 0 || n > (192<<10)-b.recent || n > (512<<20)-b.total {
		return false
	}
	b.recent += n
	b.total += n
	return true
}
