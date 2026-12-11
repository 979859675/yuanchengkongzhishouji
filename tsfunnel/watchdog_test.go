package main

import (
	"context"
	"errors"
	"net/http"
	"testing"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
)

func TestWatchdogKeyExpiryReporting(t *testing.T) {
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	wd := newTSWatchdog(clock.now, func() bool { return true }, nil, nil, nil)

	// No key expiry set (disabled in admin console).
	wd.observeStatus(context.Background(), &ipnstate.Status{
		BackendState: "Running",
		Self:         &ipnstate.PeerStatus{Online: true, Relay: "sel"},
	}, nil)
	snap := wd.snapshot()
	if snap == nil || !snap.Online || snap.KeyExpired || snap.KeyExpiryAt != 0 || snap.KeyExpiringSoon {
		t.Fatalf("no expiry snapshot = %+v", snap)
	}

	// Key expires far in the future (60 days): record timestamp, not warning yet.
	far := clock.t.Add(60 * 24 * time.Hour)
	wd.observeStatus(context.Background(), &ipnstate.Status{
		BackendState: "Running",
		Self:         &ipnstate.PeerStatus{Online: true, Relay: "sel", KeyExpiry: &far},
	}, nil)
	snap = wd.snapshot()
	if snap.KeyExpiryAt != far.Unix() || snap.KeyExpiringSoon || snap.KeyExpired {
		t.Fatalf("far expiry snapshot = %+v", snap)
	}

	// Key expires within 14 days: warn user early.
	soon := clock.t.Add(7 * 24 * time.Hour)
	wd.observeStatus(context.Background(), &ipnstate.Status{
		BackendState: "Running",
		Self:         &ipnstate.PeerStatus{Online: true, Relay: "sel", KeyExpiry: &soon},
	}, nil)
	snap = wd.snapshot()
	if !snap.KeyExpiringSoon || snap.KeyExpired || snap.KeyExpiryAt != soon.Unix() {
		t.Fatalf("soon expiry snapshot = %+v", snap)
	}
}

func TestWatchdogOfflineRebindThenRestart(t *testing.T) {
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	hostOnline := true
	rebinds := 0
	restarts := 0

	wd := newTSWatchdog(
		clock.now,
		func() bool { return hostOnline },
		func(context.Context, string) (bool, error) { rebinds++; return true, nil },
		nil,
		func(string) { restarts++ },
	)

	online := &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{Online: true}}
	offline := &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{Online: false}}

	wd.observeStatus(context.Background(), online, nil)
	if !wd.snapshot().Online {
		t.Fatal("expected online")
	}

	// First offline observation starts the outage timer, no recovery yet.
	wd.observeStatus(context.Background(), offline, nil)
	if rebinds != 0 || restarts != 0 || wd.snapshot().Online {
		t.Fatalf("at t=0 offline: rebinds=%d restarts=%d snap=%+v", rebinds, restarts, wd.snapshot())
	}

	// At 60s offline while host is online -> trigger rebind once.
	clock.t = clock.t.Add(watchdogRebindAfter)
	wd.observeStatus(context.Background(), offline, nil)
	if rebinds != 1 || restarts != 0 {
		t.Fatalf("at 60s offline: rebinds=%d restarts=%d, want 1/0", rebinds, restarts)
	}

	// At 90s offline -> still only 1 rebind, no restart yet.
	clock.t = clock.t.Add(30 * time.Second)
	wd.observeStatus(context.Background(), offline, nil)
	if rebinds != 1 || restarts != 0 {
		t.Fatalf("at 90s offline: rebinds=%d restarts=%d, want 1/0", rebinds, restarts)
	}

	// At 3m offline -> trigger clean restart once.
	clock.t = clock.t.Add(watchdogRestartAfter - watchdogRebindAfter)
	wd.observeStatus(context.Background(), offline, nil)
	if rebinds != 1 || restarts != 1 {
		t.Fatalf("at 3m offline: rebinds=%d restarts=%d, want 1/1", rebinds, restarts)
	}

	// Further polls do not fire restart a second time.
	clock.t = clock.t.Add(time.Minute)
	wd.observeStatus(context.Background(), nil, errors.New("dead"))
	if restarts != 1 {
		t.Fatalf("duplicate restart fired: %d", restarts)
	}
}

func TestWatchdogDoesNotRestartWhilePhoneHasNoInternet(t *testing.T) {
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	hostOnline := false
	rebinds := 0
	restarts := 0

	wd := newTSWatchdog(
		clock.now,
		func() bool { return hostOnline },
		func(context.Context, string) (bool, error) { rebinds++; return true, nil },
		nil,
		func(string) { restarts++ },
	)

	offline := &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{Online: false}}
	for i := 0; i < 10; i++ {
		wd.observeStatus(context.Background(), offline, nil)
		clock.t = clock.t.Add(time.Minute)
	}
	if rebinds != 0 || restarts != 0 {
		t.Fatalf("recovery triggered while phone was offline: rebinds=%d restarts=%d", rebinds, restarts)
	}

	// Once phone network comes back, the outage timer starts fresh from now.
	hostOnline = true
	wd.observeStatus(context.Background(), offline, nil)
	if rebinds != 0 || restarts != 0 {
		t.Fatalf("expected fresh outage timer after phone back online: rebinds=%d restarts=%d", rebinds, restarts)
	}
	clock.t = clock.t.Add(watchdogRebindAfter)
	wd.observeStatus(context.Background(), offline, nil)
	if rebinds != 1 || restarts != 0 {
		t.Fatalf("expected rebind 60s after phone came online: rebinds=%d restarts=%d", rebinds, restarts)
	}

	// Recovering online resets the outage timer completely.
	wd.observeStatus(context.Background(), &ipnstate.Status{
		BackendState: "Running",
		Self:         &ipnstate.PeerStatus{Online: true},
	}, nil)
	if snap := wd.snapshot(); !snap.Online || snap.UnhealthySince != 0 {
		t.Fatalf("after recovery: %+v", snap)
	}
}

func TestWatchdogRuntimeKeyExpiryRequestsLoginWithoutRestart(t *testing.T) {
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	loginStarts := 0
	restarts := 0

	wd := newTSWatchdog(
		clock.now,
		func() bool { return true },
		nil,
		func(context.Context) error { loginStarts++; return nil },
		func(string) { restarts++ },
	)

	past := clock.t.Add(-time.Hour)
	expired := &ipnstate.Status{
		BackendState: "NeedsLogin",
		Self:         &ipnstate.PeerStatus{Online: false, Expired: true, KeyExpiry: &past},
	}

	// NeedsLogin with no AuthURL triggers StartLoginInteractive once.
	wd.observeStatus(context.Background(), expired, nil)
	if loginStarts != 1 || restarts != 0 {
		t.Fatalf("loginStarts=%d restarts=%d, want 1/0", loginStarts, restarts)
	}

	// IPN bus delivers BrowseToURL; subsequent status polls preserve it and
	// never restart the process while waiting for the user to sign in.
	needsLogin := ipn.NeedsLogin
	reauthURL := "https://login.tailscale.com/a/reauth123"
	wd.observeNotify(ipn.Notify{
		State:       &needsLogin,
		BrowseToURL: &reauthURL,
	})
	for i := 0; i < 10; i++ {
		clock.t = clock.t.Add(time.Minute)
		wd.observeStatus(context.Background(), expired, nil)
	}
	snap := wd.snapshot()
	if snap.AuthURL != "https://login.tailscale.com/a/reauth123" || !snap.KeyExpired || loginStarts != 1 || restarts != 0 {
		t.Fatalf("during reauth wait: snap=%+v loginStarts=%d restarts=%d", snap, loginStarts, restarts)
	}

	// After the user signs in, AuthURL clears and state returns to online.
	wd.observeStatus(context.Background(), &ipnstate.Status{
		BackendState: "Running",
		Self:         &ipnstate.PeerStatus{Online: true},
	}, nil)
	snap = wd.snapshot()
	if !snap.Online || snap.KeyExpired || snap.AuthURL != "" {
		t.Fatalf("after reauth: %+v", snap)
	}
}

func TestControlStatusIncludesTailscaleHealth(t *testing.T) {
	app, clock, _ := newTestApp(t)
	ctl := newControlServer(t, app)

	wd := newTSWatchdog(clock.now, func() bool { return true }, nil, nil, nil)
	soon := clock.t.Add(3 * 24 * time.Hour)
	wd.observeStatus(context.Background(), &ipnstate.Status{
		BackendState: "Running",
		Self:         &ipnstate.PeerStatus{Online: true, Relay: "sel", KeyExpiry: &soon},
	}, nil)
	app.watchdog.Store(wd)

	status, out := control(t, ctl, "secret", "GET", "/control/status", "")
	if status != http.StatusOK {
		t.Fatalf("status=%d", status)
	}
	ts, ok := out["tailscale"].(map[string]any)
	if !ok {
		t.Fatalf("missing tailscale object in /control/status: %v", out)
	}
	if ts["online"] != true || ts["relay"] != "sel" || ts["key_expiring_soon"] != true {
		t.Errorf("unexpected tailscale health: %v", ts)
	}
}

func TestWatchdogRecheckSoonNeverBlocks(t *testing.T) {
	wd := newTSWatchdog(nil, nil, nil, nil, nil)
	done := make(chan struct{})
	go func() {
		for i := 0; i < 5; i++ {
			wd.recheckSoon()
		}
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("recheckSoon blocked with no poller running")
	}
	if got := len(wd.recheck); got != 1 {
		t.Fatalf("pending rechecks = %d, want 1 (coalesced)", got)
	}
}

func TestBusRetryBacksOffUntilAWatchDelivers(t *testing.T) {
	var wait time.Duration
	var got []time.Duration
	for i := 0; i < 7; i++ {
		wait = nextBusRetry(wait, false)
		got = append(got, wait)
	}
	want := []time.Duration{1, 2, 4, 8, 16, 30, 30}
	for i := range want {
		if got[i] != want[i]*time.Second {
			t.Fatalf("waits while the bus keeps failing = %v, want %v seconds", got, want)
		}
	}
	if wait = nextBusRetry(wait, true); wait != busRetryMin {
		t.Errorf("after a watch that delivered, the wait is %v, want %v", wait, busRetryMin)
	}
}
