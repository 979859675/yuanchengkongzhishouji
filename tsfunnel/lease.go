package main

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"time"
)

const (
	// screenLeaseControlTTL is how long a client keeps the phone screen after
	// a screen-mutating tool finishes, covering the think time between steps.
	screenLeaseControlTTL = 30 * time.Second
	// screenLeaseReadTTL is a short hold after a screen-reading tool (get_tree,
	// screenshot, wait) so another client does not invalidate node_ids or
	// screenshot dimensions before the reader follows up.
	screenLeaseReadTTL = 10 * time.Second

	maxOwnerNameRunes = 64
)

type screenUse int

const (
	screenNone    screenUse = iota // does not depend on or change the screen
	screenRead                     // reads screen state (tree, screenshot, wait)
	screenControl                  // drives the screen (click, type, scroll, open_app, ...)
)

// rpcCaller identifies the OAuth client making an MCP request.
type rpcCaller struct {
	ClientID   string
	ClientName string
	// Scope is the scope of the token the request came with.
	Scope string
}

func (c rpcCaller) displayName() string {
	name := strings.TrimSpace(c.ClientName)
	if name == "" {
		name = c.ClientID
	}
	runes := []rune(name)
	if len(runes) > maxOwnerNameRunes {
		return string(runes[:maxOwnerNameRunes]) + "…"
	}
	return name
}

type callerContextKey struct{}

func withCaller(ctx context.Context, c rpcCaller) context.Context {
	return context.WithValue(ctx, callerContextKey{}, c)
}

func callerFromContext(ctx context.Context) (rpcCaller, bool) {
	c, ok := ctx.Value(callerContextKey{}).(rpcCaller)
	return c, ok && c.ClientID != ""
}

type leaseConflict struct {
	OwnerID      string
	OwnerName    string
	InFlight     bool
	ActiveTool   string
	RetryAfterMs int64
}

type leaseSnapshot struct {
	Owner       string `json:"owner"`
	Mine        *bool  `json:"mine,omitempty"`
	InFlight    bool   `json:"in_flight"`
	ActiveTool  string `json:"active_tool,omitempty"`
	ExpiresInMs *int64 `json:"expires_in_ms,omitempty"`
}

// screenLease serializes multi-step phone screen sessions across OAuth clients.
// One client holds the screen from its first screen tool until its idle TTL
// expires; another client calling a screen tool in the meantime is rejected
// immediately with busy rather than interleaved or queued.
type screenLease struct {
	mu         sync.Mutex
	now        func() time.Time
	ownerID    string
	ownerName  string
	inFlight   int
	activeTool string
	expiresAt  time.Time
	hasControl bool
}

func newScreenLease(now func() time.Time) *screenLease {
	return &screenLease{now: now}
}

func (l *screenLease) expireIfIdleLocked(now time.Time) {
	if l.ownerID != "" && l.inFlight == 0 && !now.Before(l.expiresAt) {
		l.resetLocked()
	}
}

func (l *screenLease) resetLocked() {
	l.ownerID = ""
	l.ownerName = ""
	l.inFlight = 0
	l.activeTool = ""
	l.expiresAt = time.Time{}
	l.hasControl = false
}

func (l *screenLease) ttlForLocked(use screenUse) time.Duration {
	if l.hasControl || use == screenControl {
		return screenLeaseControlTTL
	}
	return screenLeaseReadTTL
}

// acquire claims or renews the screen lease for caller. When another client
// currently holds the lease, it returns a conflict immediately without
// blocking. On success, it returns a release function (which must be called
// when the tool completes) and the idle TTL that will apply on completion.
func (l *screenLease) acquire(caller rpcCaller, tool string, use screenUse) (func(), time.Duration, *leaseConflict) {
	if use == screenNone || caller.ClientID == "" {
		return func() {}, 0, nil
	}

	l.mu.Lock()
	defer l.mu.Unlock()

	now := l.now()
	l.expireIfIdleLocked(now)

	if l.ownerID != "" && l.ownerID != caller.ClientID {
		var retryMs int64
		if l.inFlight > 0 {
			retryMs = l.ttlForLocked(screenNone).Milliseconds()
		} else {
			rem := l.expiresAt.Sub(now)
			retryMs = int64((rem + time.Millisecond - 1) / time.Millisecond)
			if retryMs < 1 {
				retryMs = 1
			}
		}
		return nil, 0, &leaseConflict{
			OwnerID:      l.ownerID,
			OwnerName:    l.ownerName,
			InFlight:     l.inFlight > 0,
			ActiveTool:   l.activeTool,
			RetryAfterMs: retryMs,
		}
	}

	l.ownerID = caller.ClientID
	l.ownerName = caller.displayName()
	l.inFlight++
	l.activeTool = tool
	if use == screenControl {
		l.hasControl = true
	}
	ttl := l.ttlForLocked(use)

	var once sync.Once
	return func() {
		once.Do(func() {
			l.finish(caller.ClientID, use)
		})
	}, ttl, nil
}

func (l *screenLease) finish(clientID string, use screenUse) {
	l.mu.Lock()
	defer l.mu.Unlock()

	if l.ownerID != clientID {
		return
	}
	if l.inFlight > 0 {
		l.inFlight--
	}
	if l.inFlight == 0 {
		l.activeTool = ""
	}
	nextExpiry := l.now().Add(l.ttlForLocked(use))
	if nextExpiry.After(l.expiresAt) {
		l.expiresAt = nextExpiry
	}
}

// clear drops any active lease (used when all clients are revoked).
func (l *screenLease) clear() {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.resetLocked()
}

// clearOwner drops the lease only when it belongs to clientID (used when one
// client is revoked).
func (l *screenLease) clearOwner(clientID string) {
	if clientID == "" {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.ownerID == clientID {
		l.resetLocked()
	}
}

// snapshot returns the currently active lease, or nil if the screen is free.
func (l *screenLease) snapshot(viewerID string) *leaseSnapshot {
	l.mu.Lock()
	defer l.mu.Unlock()

	now := l.now()
	l.expireIfIdleLocked(now)
	if l.ownerID == "" {
		return nil
	}
	snap := &leaseSnapshot{
		Owner:    l.ownerName,
		InFlight: l.inFlight > 0,
	}
	if viewerID != "" {
		mine := l.ownerID == viewerID
		snap.Mine = &mine
	}
	if l.inFlight > 0 {
		snap.ActiveTool = l.activeTool
	} else {
		rem := l.expiresAt.Sub(now)
		ms := int64((rem + time.Millisecond - 1) / time.Millisecond)
		if ms < 1 {
			ms = 1
		}
		snap.ExpiresInMs = &ms
	}
	return snap
}

func formatConflictMessage(c *leaseConflict) string {
	if c.InFlight {
		if c.ActiveTool != "" {
			return fmt.Sprintf("Another client (%s) is currently using the phone screen (%s).", c.OwnerName, c.ActiveTool)
		}
		return fmt.Sprintf("Another client (%s) is currently using the phone screen.", c.OwnerName)
	}
	secs := (c.RetryAfterMs + 999) / 1000
	if secs < 1 {
		secs = 1
	}
	return fmt.Sprintf("Another client (%s) holds the phone screen lease for %ds more.", c.OwnerName, secs)
}
