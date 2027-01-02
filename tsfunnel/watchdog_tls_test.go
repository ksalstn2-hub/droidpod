package main

import (
	"context"
	"errors"
	"net"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"tailscale.com/ipn/ipnstate"
)

type stallFixture struct {
	w                     *tsWatchdog
	s                     transportStats
	now                   time.Time
	online, ran, timedOut bool
	binds, exits, probes  int
}

func newStallFixture(path string, at time.Time) *stallFixture {
	f := &stallFixture{now: at, online: true, ran: true, timedOut: true}
	f.w = newTSWatchdog(func() time.Time { return f.now }, func() bool { return f.online },
		func(_ context.Context, reason string) (bool, error) {
			if reason != tlsStallReason {
				panic("unexpected rebind")
			}
			f.binds++
			return f.ran, nil
		}, nil, func(reason string) {
			if reason != tlsStallReason {
				panic("unexpected restart")
			}
			f.exits++
		})
	f.w.tls = &tlsRecovery{stats: &f.s, path: path, probe: func(context.Context) bool { f.probes++; return f.timedOut }}
	f.poll()
	return f
}

func stallTest(t *testing.T) *stallFixture {
	return newStallFixture(filepath.Join(t.TempDir(), "tls-restart"), time.Unix(1800000000, 0))
}

func (f *stallFixture) poll() {
	f.w.observeStatus(context.Background(), &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{Online: true}}, nil)
}
func (f *stallFixture) event(err error) {
	f.s.handshakeWithClock(handshakeTiming{}, 0, false, err, f.w.now)
}
func (f *stallFixture) series(n int, step time.Duration) {
	for i := 0; i < n; i++ {
		f.now = f.now.Add(step)
		f.event(context.DeadlineExceeded)
		f.s.take()
		f.poll()
	}
}
func (f *stallFixture) phase() { f.series(6, 24*time.Second) }

func TestTLSStallGates(t *testing.T) {
	f := stallTest(t)
	f.series(5, 30*time.Second)
	f.event(errors.New("not timeout"))
	f.poll()
	if f.probes != 0 {
		t.Fatal("five timeouts")
	}
	f.series(1, 0)
	if f.binds != 1 {
		t.Fatal("threshold missed")
	}
	f.series(70, 0)
	f.now = f.now.Add(3 * time.Minute)
	f.poll()
	if f.exits != 0 {
		t.Fatal("aged burst")
	}
	f.phase()
	if f.exits != 0 || f.binds != 1 {
		t.Fatal("gap or cooldown")
	}
	g := stallTest(t)
	g.series(6, 23*time.Second)
	if g.probes != 0 {
		t.Fatal("short span")
	}
	g.series(1, 5*time.Second)
	if g.binds != 1 {
		t.Fatal("two minute boundary")
	}
}

func TestTLSStallSuccess(t *testing.T) {
	f := stallTest(t)
	f.series(5, 30*time.Second)
	f.event(nil)
	f.series(1, 0)
	if f.binds != 0 {
		t.Fatal("ignored success between polls")
	}
	f.series(5, 24*time.Second)
	f.event(nil)
	f.phase()
	if f.binds != 1 || f.exits != 0 {
		t.Fatal("success failed to clear escalation")
	}
	f.now = f.now.Add(10 * time.Minute)
	f.phase()
	if f.binds != 2 {
		t.Fatal("cooldown did not expire")
	}
}

func TestTLSStallRestartBudget(t *testing.T) {
	f := stallTest(t)
	f.phase()
	if f.binds != 1 || f.exits != 0 {
		t.Fatal("first stage")
	}
	f.phase()
	f.phase()
	if f.exits != 1 {
		t.Fatal("must restart once")
	}
	path := f.w.tls.path
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	at, err := time.Parse(time.RFC3339Nano, string(b))
	if err != nil {
		t.Fatal(err)
	}
	g := newStallFixture(path, at.Add(3*time.Second))
	g.s.authenticated.Store(true)
	g.phase()
	g.phase()
	if g.exits != 0 || g.w.tls.reserve(at.Add(time.Hour-time.Nanosecond)) {
		t.Fatal("hourly cap lost")
	}
	h := newStallFixture(path, at.Add(time.Hour))
	h.event(nil)
	h.phase()
	h.phase()
	if h.exits != 0 {
		t.Fatal("TLS alone rearmed restart")
	}
	h.s.authenticated.Store(true)
	h.series(3, 24*time.Second)
	if h.exits != 1 {
		t.Fatal("authenticated recovery did not rearm")
	}
}

func TestTLSStallOffline(t *testing.T) {
	for _, mode := range []string{"host", "node", "probe", "login"} {
		t.Run(mode, func(t *testing.T) {
			f := stallTest(t)
			f.phase()
			switch mode {
			case "host":
				f.online = false
				f.phase()
				f.online = true
			case "node":
				f.w.observeStatus(t.Context(), &ipnstate.Status{BackendState: "Running"}, nil)
			case "probe":
				f.w.observeStatus(t.Context(), nil, context.DeadlineExceeded)
			case "login":
				f.w.observeStatus(t.Context(), &ipnstate.Status{BackendState: "NeedsLogin"}, nil)
			}
			f.phase()
			if f.exits != 0 || f.binds != 1 {
				t.Fatal("offline escalation")
			}
		})
	}
}

func TestTLSStallProbeAndRebind(t *testing.T) {
	f := stallTest(t)
	f.timedOut = false
	f.phase()
	f.series(2, 24*time.Second)
	if f.probes != 1 || f.binds != 0 {
		t.Fatal("healthy probe or throttle")
	}
	f.ran = false
	f.timedOut = true
	f.phase()
	if f.binds == 0 || f.s.stall.rebound || f.exits != 0 {
		t.Fatal("skipped rebind")
	}
	f.w.tls.probe = func(context.Context) bool { f.event(nil); return true }
	f.ran = true
	n := f.binds
	f.phase()
	if f.binds != n || f.exits != 0 {
		t.Fatal("success during probe")
	}
}

func TestTLSStallFailClosed(t *testing.T) {
	var w *tsWatchdog
	w.checkTLS(t.Context())
	w = &tsWatchdog{}
	w.checkTLS(t.Context())
	w = newTSWatchdog(nil, nil, nil, nil, nil)
	w.tls = &tlsRecovery{}
	w.tls.reset()
	w.checkTLS(t.Context())
	f := stallTest(t)
	f.w.onRestart = nil
	f.phase()
	f.phase()
	if f.w.restarted {
		t.Fatal("nil restart")
	}
	r := f.w.tls
	if err := os.WriteFile(r.path, []byte("bad"), 0600); err != nil {
		t.Fatal(err)
	}
	f.s.authenticated.Store(true)
	if r.reserve(f.now) {
		t.Fatal("corrupt state")
	}
	r.path = filepath.Join(t.TempDir(), "missing", "ledger")
	if r.reserve(f.now) {
		t.Fatal("unwritable state")
	}
}

func TestTLSStallConcurrentStats(t *testing.T) {
	f := stallTest(t)
	var wg sync.WaitGroup
	wg.Go(func() {
		for range 500 {
			f.event(context.DeadlineExceeded)
			f.event(nil)
		}
	})
	wg.Go(func() {
		for range 500 {
			f.s.take()
			f.s.snapshot()
		}
	})
	for range 500 {
		f.poll()
	}
	wg.Wait()
}

func TestTLSStallSaturation(t *testing.T) {
	f := stallTest(t)
	slots := make(chan struct{}, maxPublicConns)
	f.w.tls.slots = slots
	for range tlsBusySlots {
		slots <- struct{}{}
	}
	f.phase()
	if f.probes != 0 {
		t.Fatal("accept queue pressure")
	}
	<-slots
	f.poll()
	if f.binds != 1 {
		t.Fatal("pressure cleared")
	}
}

func TestTLSStallProbeDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		c, peer := net.Pipe()
		defer c.Close()
		defer peer.Close()
		start := time.Now()
		if !probeTLSDeadline(t.Context(), c, "test.invalid") || time.Since(start) != 20*time.Second {
			t.Fatal("TLS deadline")
		}
		c2, peer2 := net.Pipe()
		defer c2.Close()
		peer2.Close()
		if probeTLSDeadline(t.Context(), c2, "test.invalid") {
			t.Fatal("EOF counted")
		}
	})
}

func TestTLSStallAuthenticated(t *testing.T) {
	f := stallTest(t)
	a := newApp(t.TempDir(), "", "")
	a.transport.Store(&f.s)
	req := httptest.NewRequest("GET", "/", nil)
	req.Header.Set("Authorization", "Bearer test")
	a.authenticateBearer(req)
	if f.s.authenticated.Load() {
		t.Fatal("invalid bearer")
	}
	a.state.Tokens[tokenHash("test")] = TokenRecord{ClientID: "client"}
	a.authenticateBearer(req)
	if !f.s.authenticated.Load() {
		t.Fatal("valid bearer")
	}
}
