package main

import (
	"context"
	"fmt"
	"log"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
)

const (
	keyExpiryWarnWindow  = 14 * 24 * time.Hour
	watchdogPollInterval = 30 * time.Second
	watchdogRebindAfter  = 60 * time.Second
	watchdogRestartAfter = 3 * time.Minute
)

// watchdogRecheckDelays are the extra status reads after a network rebind,
// measured from the rebind, so a recovery shows up within seconds instead of
// waiting for the next poll tick.
var watchdogRecheckDelays = []time.Duration{3 * time.Second, 10 * time.Second}

// tailscaleHealth summarizes the live tsnet node status for the Android app.
type tailscaleHealth struct {
	BackendState    string `json:"backend_state"`
	Online          bool   `json:"online"`
	Relay           string `json:"relay,omitempty"`
	KeyExpired      bool   `json:"key_expired"`
	KeyExpiryAt     int64  `json:"key_expiry_at,omitempty"`
	KeyExpiringSoon bool   `json:"key_expiring_soon,omitempty"`
	AuthURL         string `json:"auth_url,omitempty"`
	UnhealthySince  int64  `json:"unhealthy_since,omitempty"`
}

// tsWatchdog tracks Tailscale node health after tsnet.Up, surfaces runtime
// key expiry / NeedsLogin transitions to the Android app, and triggers a
// rebind (then a clean process restart) if the node stays stuck offline while
// the phone's network is up.
type tsWatchdog struct {
	mu sync.Mutex

	now          func() time.Time
	hostOnline   func() bool
	rebind       func(context.Context, string) (bool, error)
	startLogin   func(context.Context) error
	onRestart    func(reason string)
	rebindAfter  time.Duration
	restartAfter time.Duration

	health            tailscaleHealth
	hasSnapshot       bool
	wasOnline         bool
	unhealthySince    time.Time
	reboundForOutage  bool
	loginRequested    bool
	lastLoggedAuthURL string
	lastOfflineReason string
	restarted         bool

	recheck chan struct{}
}

func newTSWatchdog(
	now func() time.Time,
	hostOnline func() bool,
	rebind func(context.Context, string) (bool, error),
	startLogin func(context.Context) error,
	onRestart func(reason string),
) *tsWatchdog {
	if now == nil {
		now = time.Now
	}
	if hostOnline == nil {
		hostOnline = func() bool { return true }
	}
	return &tsWatchdog{
		now:          now,
		hostOnline:   hostOnline,
		rebind:       rebind,
		startLogin:   startLogin,
		onRestart:    onRestart,
		rebindAfter:  watchdogRebindAfter,
		restartAfter: watchdogRestartAfter,
		recheck:      make(chan struct{}, 1),
	}
}

// recheckSoon asks the poller to read Tailscale status again shortly. Called
// after a network-driven rebind; it never blocks.
func (w *tsWatchdog) recheckSoon() {
	select {
	case w.recheck <- struct{}{}:
	default:
	}
}

func (w *tsWatchdog) snapshot() *tailscaleHealth {
	w.mu.Lock()
	defer w.mu.Unlock()
	if !w.hasSnapshot {
		return nil
	}
	cp := w.health
	return &cp
}

// observeNotify handles asynchronous IPN bus events (notably BrowseToURL when
// a node key expires at runtime and StartLoginInteractive issues a new URL).
func (w *tsWatchdog) observeNotify(n ipn.Notify) {
	w.mu.Lock()
	defer w.mu.Unlock()

	if n.BrowseToURL != nil {
		if url := strings.TrimSpace(*n.BrowseToURL); url != "" {
			w.health.AuthURL = url
			w.hasSnapshot = true
			if url != w.lastLoggedAuthURL {
				w.lastLoggedAuthURL = url
				emit("TS_NEEDS_LOGIN=%s", url)
			}
		}
	}
	if n.State != nil {
		state := n.State.String()
		w.health.BackendState = state
		w.hasSnapshot = true
		if *n.State == ipn.NeedsLogin {
			w.health.Online = false
			w.unhealthySince = time.Time{}
			w.health.UnhealthySince = 0
			w.reboundForOutage = false
			if w.lastOfflineReason != "needs_login" {
				w.lastOfflineReason = "needs_login"
				emit("TS_OFFLINE=needs_login")
			}
		}
	}
}

// observeStatus updates the health snapshot from a Tailscale status response
// and runs any needed recovery step.
func (w *tsWatchdog) observeStatus(ctx context.Context, st *ipnstate.Status, probeErr error) {
	now := w.now()

	var (
		needLoginCall bool
		needRebind    bool
		restartReason string
	)

	w.mu.Lock()
	if probeErr != nil || st == nil {
		// Treat a local status failure as unhealthy when the host is online.
		w.health.Online = false
		w.hasSnapshot = true
		if w.wasOnline {
			w.wasOnline = false
			w.lastOfflineReason = "status_error"
			emit("TS_OFFLINE=status_error")
		}
		needRebind, restartReason = w.advanceUnhealthyLocked(now)
		w.mu.Unlock()
		w.runRecovery(ctx, false, needRebind, restartReason)
		return
	}

	h := tailscaleHealth{
		BackendState: st.BackendState,
		AuthURL:      strings.TrimSpace(st.AuthURL),
	}
	if h.AuthURL == "" && (st.BackendState == "NeedsLogin" || (st.Self != nil && st.Self.Expired)) {
		// Keep a BrowseToURL delivered via WatchIPNBus if Status doesn't echo it.
		h.AuthURL = w.health.AuthURL
	}
	if st.Self != nil {
		h.Online = st.Self.Online
		h.Relay = st.Self.Relay
		h.KeyExpired = st.Self.Expired
		if st.Self.KeyExpiry != nil && !st.Self.KeyExpiry.IsZero() {
			exp := *st.Self.KeyExpiry
			h.KeyExpiryAt = exp.Unix()
			if h.KeyExpired || !exp.After(now) || exp.Sub(now) <= keyExpiryWarnWindow {
				h.KeyExpiringSoon = true
			}
		}
	}

	needsLogin := h.BackendState == "NeedsLogin" || h.KeyExpired
	healthy := h.BackendState == "Running" && h.Online && !h.KeyExpired

	if healthy {
		h.AuthURL = ""
		h.UnhealthySince = 0
		w.unhealthySince = time.Time{}
		w.reboundForOutage = false
		w.loginRequested = false
		w.lastLoggedAuthURL = ""
		if w.hasSnapshot && (!w.wasOnline || w.lastOfflineReason != "") {
			emit("TS_ONLINE")
		}
		w.wasOnline = true
		w.lastOfflineReason = ""
		w.health = h
		w.hasSnapshot = true
		w.mu.Unlock()
		return
	}

	w.wasOnline = false
	if needsLogin {
		h.Online = false
		h.UnhealthySince = 0
		w.unhealthySince = time.Time{}
		w.reboundForOutage = false

		reason := "needs_login"
		if h.KeyExpired {
			reason = "key_expired"
		}
		if w.lastOfflineReason != reason {
			w.lastOfflineReason = reason
			emit("TS_OFFLINE=%s", reason)
		}
		if h.AuthURL != "" && h.AuthURL != w.lastLoggedAuthURL {
			w.lastLoggedAuthURL = h.AuthURL
			emit("TS_NEEDS_LOGIN=%s", h.AuthURL)
		}
		if h.AuthURL == "" && !w.loginRequested && w.startLogin != nil {
			w.loginRequested = true
			needLoginCall = true
		}
		w.health = h
		w.hasSnapshot = true
		w.mu.Unlock()
		w.runRecovery(ctx, needLoginCall, false, "")
		return
	}

	// Offline or stuck backend (not NeedsLogin).
	reason := strings.ToLower(strings.TrimSpace(h.BackendState))
	if reason == "" || reason == "running" {
		reason = "offline"
	}
	if w.lastOfflineReason != reason {
		w.lastOfflineReason = reason
		emit("TS_OFFLINE=%s", reason)
	}
	needRebind, restartReason = w.advanceUnhealthyLocked(now)
	if !w.unhealthySince.IsZero() {
		h.UnhealthySince = w.unhealthySince.Unix()
	}
	w.health = h
	w.hasSnapshot = true
	w.mu.Unlock()

	w.runRecovery(ctx, false, needRebind, restartReason)
}

// advanceUnhealthyLocked tracks how long the node has been offline while the
// phone itself has internet access. Caller holds w.mu.
func (w *tsWatchdog) advanceUnhealthyLocked(now time.Time) (needRebind bool, restartReason string) {
	if !w.hostOnline() {
		// The phone itself has no network; pause the outage timer so we don't
		// thrash restarts while in airplane mode or a tunnel.
		w.unhealthySince = time.Time{}
		w.reboundForOutage = false
		return false, ""
	}
	if w.unhealthySince.IsZero() {
		w.unhealthySince = now
		return false, ""
	}
	elapsed := now.Sub(w.unhealthySince)
	if elapsed >= w.restartAfter && !w.restarted {
		w.restarted = true
		return false, fmt.Sprintf("tailscale offline for %s", elapsed.Round(time.Second))
	}
	if elapsed >= w.rebindAfter && !w.reboundForOutage {
		w.reboundForOutage = true
		return true, ""
	}
	return false, ""
}

func (w *tsWatchdog) runRecovery(ctx context.Context, needLogin, needRebind bool, restartReason string) {
	if needLogin && w.startLogin != nil {
		lctx, cancel := context.WithTimeout(ctx, 15*time.Second)
		err := w.startLogin(lctx)
		cancel()
		if err != nil {
			log.Printf("[Watchdog] StartLoginInteractive failed: %v", err)
			w.mu.Lock()
			w.loginRequested = false
			w.mu.Unlock()
		}
	}
	if needRebind && w.rebind != nil {
		rctx, cancel := context.WithTimeout(ctx, 15*time.Second)
		_, _ = w.rebind(rctx, "watchdog_offline")
		cancel()
	}
	if restartReason != "" {
		emit("TS_WATCHDOG_RESTART=%s", restartReason)
		if w.onRestart != nil {
			w.onRestart(restartReason)
		}
	}
}

// run starts both the IPN bus watcher and the periodic status poller until ctx
// is cancelled.
func (w *tsWatchdog) run(ctx context.Context, lc *local.Client, pollInterval time.Duration) {
	if pollInterval <= 0 {
		pollInterval = watchdogPollInterval
	}

	// Seed immediately so /control/status has tailscale health right away.
	w.pollOnce(ctx, lc)

	go w.watchBus(ctx, lc)

	ticker := time.NewTicker(pollInterval)
	defer ticker.Stop()
	recheckTimer := time.NewTimer(time.Hour)
	recheckTimer.Stop()
	defer recheckTimer.Stop()
	step := -1 // index into watchdogRecheckDelays of the pending recheck
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			w.pollOnce(ctx, lc)
		case <-w.recheck:
			step = 0
			recheckTimer.Reset(watchdogRecheckDelays[0])
		case <-recheckTimer.C:
			w.pollOnce(ctx, lc)
			if h := w.snapshot(); h != nil && h.Online {
				step = -1
				continue
			}
			if step >= 0 && step+1 < len(watchdogRecheckDelays) {
				recheckTimer.Reset(watchdogRecheckDelays[step+1] - watchdogRecheckDelays[step])
				step++
			} else {
				step = -1
			}
		}
	}
}

func (w *tsWatchdog) pollOnce(ctx context.Context, lc *local.Client) {
	pctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	st, err := lc.StatusWithoutPeers(pctx)
	cancel()
	w.observeStatus(ctx, st, err)
}

const (
	busRetryMin = time.Second
	busRetryMax = 30 * time.Second
)

// nextBusRetry is how long to wait before watching the bus again: short
// after a watch that delivered something, doubling while watches keep
// failing, so a bus that drops every connection at once is not hammered.
func nextBusRetry(prev time.Duration, delivered bool) time.Duration {
	if delivered || prev <= 0 {
		return busRetryMin
	}
	if prev >= busRetryMax/2 {
		return busRetryMax
	}
	return prev * 2
}

func (w *tsWatchdog) watchBus(ctx context.Context, lc *local.Client) {
	var wait time.Duration
	for {
		if ctx.Err() != nil {
			return
		}
		delivered := false
		watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
		if err == nil {
			for {
				n, err := watcher.Next()
				if err != nil {
					_ = watcher.Close()
					break
				}
				delivered = true
				w.observeNotify(n)
			}
		}
		// Every way out of a watch waits before the next one. A watch that
		// opens and fails at once would otherwise spin without a pause.
		wait = nextBusRetry(wait, delivered)
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
		}
	}
}
