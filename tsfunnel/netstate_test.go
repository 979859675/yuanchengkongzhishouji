package main

import (
	"context"
	"errors"
	"net/http"
	"testing"
	"time"
)

func TestParseAndroidIfaces(t *testing.T) {
	ifaces, first := parseAndroidIfaces("wlan0=192.168.1.10/24;wlan0=fd00::10/64;rmnet0=10.0.0.2/32;lo=127.0.0.1/8;bad=notcidr")
	if first != "wlan0" {
		t.Fatalf("first = %q, want wlan0", first)
	}
	if len(ifaces) != 2 {
		t.Fatalf("len(ifaces) = %d, want 2 (wlan0, rmnet0)", len(ifaces))
	}
	if ifaces[0].Name != "wlan0" || len(ifaces[0].AltAddrs) != 2 {
		t.Errorf("wlan0 = %+v, want 2 addresses", ifaces[0])
	}
	if ifaces[1].Name != "rmnet0" || len(ifaces[1].AltAddrs) != 1 {
		t.Errorf("rmnet0 = %+v, want 1 address", ifaces[1])
	}

	// Empty or invalid input falls back to synthetic wlan0 so netmon can still
	// proceed over DERP.
	updateAndroidIfaces("", "")
	got, err := currentAndroidIfaces()
	if err != nil || len(got) != 1 || got[0].Name != "wlan0" {
		t.Fatalf("fallback ifaces = %+v (err=%v), want 1 synthetic wlan0", got, err)
	}
}

func TestNetworkManagerCooldownAndOffline(t *testing.T) {
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	nm := newNetworkManager(clock.now)

	rebinds := 0
	nm.setRebind(func(context.Context) error {
		rebinds++
		return nil
	})

	// Offline update does not trigger rebind and flips online=false.
	rebound, err := nm.applyUpdate(context.Background(), "", "", false, "lost")
	if err != nil || rebound || rebinds != 0 || nm.isOnline() {
		t.Fatalf("offline update: rebound=%v err=%v rebinds=%d online=%v", rebound, err, rebinds, nm.isOnline())
	}

	// Back online triggers rebind immediately.
	rebound, err = nm.applyUpdate(context.Background(), "rmnet0=10.0.0.5/32", "rmnet0", true, "available")
	if err != nil || !rebound || rebinds != 1 || !nm.isOnline() {
		t.Fatalf("online update: rebound=%v err=%v rebinds=%d online=%v", rebound, err, rebinds, nm.isOnline())
	}

	// Rapid follow-up within cooldown is suppressed, though ifaces still update.
	clock.t = clock.t.Add(500 * time.Millisecond)
	rebound, err = nm.applyUpdate(context.Background(), "wlan0=192.168.1.20/24", "wlan0", true, "link_props")
	if err != nil || rebound || rebinds != 1 {
		t.Fatalf("within cooldown: rebound=%v err=%v rebinds=%d", rebound, err, rebinds)
	}
	got, _ := currentAndroidIfaces()
	if len(got) != 1 || got[0].Name != "wlan0" {
		t.Fatalf("ifaces not updated during cooldown: %+v", got)
	}

	// After cooldown expires, rebind runs again.
	clock.t = clock.t.Add(rebindCooldown)
	rebound, err = nm.applyUpdate(context.Background(), "wlan0=192.168.1.20/24", "wlan0", true, "roam")
	if err != nil || !rebound || rebinds != 2 {
		t.Fatalf("after cooldown: rebound=%v err=%v rebinds=%d", rebound, err, rebinds)
	}
}

func TestControlNetworkEndpoint(t *testing.T) {
	app, clock, _ := newTestApp(t)
	ctl := newControlServer(t, app)

	rebindErr := error(nil)
	rebinds := 0
	app.net.setRebind(func(context.Context) error {
		rebinds++
		return rebindErr
	})

	status, out := control(t, ctl, "secret", "POST", "/control/network",
		`{"ifaces":"wlan0=192.168.1.44/24","default_iface":"wlan0","online":true,"reason":"wifi"}`)
	if status != http.StatusOK || out["ok"] != true || out["rebound"] != true || out["online"] != true || rebinds != 1 {
		t.Fatalf("network online: status=%d body=%v rebinds=%d", status, out, rebinds)
	}

	// Offline skips rebind and marks host offline.
	status, out = control(t, ctl, "secret", "POST", "/control/network", `{"online":false,"reason":"lost"}`)
	if status != http.StatusOK || out["ok"] != true || out["rebound"] != false || out["online"] != false || app.net.isOnline() {
		t.Fatalf("network offline: status=%d body=%v online=%v", status, out, app.net.isOnline())
	}

	// Rebind errors surface as 502 while preserving the updated online state.
	clock.t = clock.t.Add(rebindCooldown + time.Second)
	rebindErr = errors.New("boom")
	status, out = control(t, ctl, "secret", "POST", "/control/network", `{"ifaces":"rmnet0=10.1.2.3/32","online":true}`)
	if status != http.StatusBadGateway || out["ok"] != false || out["rebound"] != true || !app.net.isOnline() {
		t.Fatalf("network rebind failure: status=%d body=%v", status, out)
	}

	// Malformed JSON is rejected with 400.
	if status, _ := control(t, ctl, "secret", "POST", "/control/network", "{bad"); status != http.StatusBadRequest {
		t.Fatalf("bad json: status=%d, want 400", status)
	}
}
