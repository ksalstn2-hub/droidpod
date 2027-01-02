package main

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"os"
	"strings"
	"time"
)

const (
	tlsBusySlots       = 3 * maxPublicConns / 4
	tlsMinTimeouts     = 6
	tlsMinSpan         = 2 * time.Minute
	tlsMaxGap          = 90 * time.Second
	tlsProbeCooldown   = time.Minute
	tlsRebindCooldown  = 10 * time.Minute
	tlsRestartCooldown = time.Hour
	tlsStallReason     = "watchdog_tls_stall"
)

// Protected by transportStats.mu, independent of the reporting window.
// Both stages require a fresh series of completed timeouts.
type tlsStall struct {
	first, last time.Time
	count       int
	rebound     bool
}

func (s *tlsStall) timeout(now time.Time) {
	if now.Before(s.last) || now.Sub(s.last) > tlsMaxGap {
		*s = tlsStall{}
	}
	if s.count == 0 {
		s.first = now
	}
	s.last = now
	s.count++
}

type tlsRecovery struct {
	stats               *transportStats
	slots               <-chan struct{}
	path                string
	probe               func(context.Context) bool
	nextProbe, nextBind time.Time // guarded by stats.mu, survive a successful handshake
}

func (r *tlsRecovery) reset() {
	if r == nil || r.stats == nil {
		return
	}
	r.stats.mu.Lock()
	r.stats.stall = tlsStall{}
	r.stats.mu.Unlock()
}

// Same pinned destination and address filter as controlFunnelCheck. Require
// TCP success followed by a TLS deadline. DNS, TCP and cert errors don't vote.
func (a *App) funnelTLSTimedOut(ctx context.Context) bool {
	host := hostOnly(a.publicBase)
	if !a.funnelMode || !strings.HasSuffix(host, ".ts.net") || !a.checkingFunnel.CompareAndSwap(false, true) {
		return false
	}
	defer a.checkingFunnel.Store(false)
	d := net.Dialer{Timeout: 8 * time.Second, Control: publicProbeAddress}
	c, err := d.DialContext(ctx, "tcp", net.JoinHostPort(host, "443"))
	if err != nil {
		return false
	}
	defer c.Close()
	return probeTLSDeadline(ctx, c, host)
}

func probeTLSDeadline(ctx context.Context, c net.Conn, host string) bool {
	hctx, cancel := context.WithTimeout(ctx, publicHeaderTimeout)
	defer cancel()
	err := tls.Client(c, &tls.Config{ServerName: host}).HandshakeContext(hctx)
	if ctx.Err() != nil {
		return false
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	// A connection deadline set by crypto/tls on context expiry surfaces as
	// a timeout net.Error on some transports rather than the context error.
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

// One poller. Never hold either mutex across I/O or callbacks. Lock order
// is watchdog then stats, including asynchronous IPN notifications.
func (w *tsWatchdog) checkTLS(ctx context.Context) {
	if w == nil || w.tls == nil || w.tls.stats == nil || w.now == nil || w.hostOnline == nil || w.rebind == nil {
		return
	}
	r := w.tls
	s := r.stats
	if r.probe == nil || ctx.Err() != nil || !w.hostOnline() {
		r.reset()
		return
	}
	now := w.now()
	s.mu.Lock()
	v := s.stall
	okCount := s.lifetime.OK
	// Near saturation a self-check may time out in the accept queue.
	if len(r.slots) >= tlsBusySlots || v.count < tlsMinTimeouts || v.last.Sub(v.first) < tlsMinSpan ||
		now.Before(v.last) || now.Sub(v.last) > watchdogPollInterval ||
		now.Before(r.nextProbe) || (!v.rebound && now.Before(r.nextBind)) ||
		(v.rebound && w.onRestart == nil) {
		s.mu.Unlock()
		return
	}
	r.nextProbe = now.Add(tlsProbeCooldown)
	s.mu.Unlock()

	// A success, offline transition or long gap invalidates the decision
	// even if it arrives during the probe, rebind or durable reservation.
	valid := func(commit func()) bool {
		if ctx.Err() != nil || !w.hostOnline() {
			r.reset()
			return false
		}
		w.mu.Lock()
		defer w.mu.Unlock()
		s.mu.Lock()
		defer s.mu.Unlock()
		if len(r.slots) >= tlsBusySlots || w.restarted || !w.health.Online || w.health.BackendState != "Running" ||
			s.lifetime.OK != okCount || s.stall.first != v.first || s.stall.rebound != v.rebound {
			return false
		}
		if commit != nil {
			commit()
		}
		return true
	}
	if !valid(nil) || !r.probe(ctx) || !valid(nil) {
		return
	}
	if !v.rebound {
		bctx, cancel := context.WithTimeout(ctx, 15*time.Second)
		ran, _ := w.rebind(bctx, tlsStallReason)
		cancel()
		if ran {
			now = w.now()
			s.mu.Lock()
			r.nextBind = now.Add(tlsRebindCooldown)
			s.mu.Unlock()
			valid(func() { s.stall = tlsStall{rebound: true, last: now} })
		}
		return
	}
	if !valid(func() { w.restarted = true }) {
		return
	}
	if !r.reserve(w.now()) {
		w.mu.Lock()
		w.restarted = false
		w.mu.Unlock()
		return
	}
	w.runRecovery(ctx, false, false, tlsStallReason)
}

// TsSupervisor runs one child at a time. Reserve before signaling exit.
// After the first restart require a valid bearer in this process: unauthenticated
// TLS successes alone must never rearm an endless sequence of hourly restarts.
func (r *tlsRecovery) reserve(now time.Time) bool {
	if r == nil || r.stats == nil || r.path == "" {
		return false
	}
	data, err := os.ReadFile(r.path)
	if err == nil {
		last, e := time.Parse(time.RFC3339Nano, string(data))
		// A wall clock that jumped backwards (NTP/network time sync) must not
		// lock the cooldown until the clock catches up.
		if e != nil || (!now.Before(last) && now.Sub(last) < tlsRestartCooldown) || !r.stats.authenticated.Load() {
			return false
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return false
	}
	return writeFileAtomic(r.path, []byte(now.UTC().Format(time.RFC3339Nano))) == nil
}
