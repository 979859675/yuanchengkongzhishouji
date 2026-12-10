package main

import (
	"context"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
)

const (
	localRebindPath = "droidpod-rebind"
	rebindCooldown  = 2 * time.Second
)

func init() {
	// Register a localapi hook so tsfunnel can ask its own tsnet LocalBackend
	// to poll netmon and rebind magicsock sockets when Android reports a
	// network change or the watchdog detects a stuck connection.
	localapi.Register(localRebindPath, func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if !h.PermitWrite {
			http.Error(w, "rebind denied", http.StatusForbidden)
			return
		}
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		lb := h.LocalBackend()
		if lb == nil {
			http.Error(w, "backend unavailable", http.StatusServiceUnavailable)
			return
		}
		if nm := lb.NetMon(); nm != nil {
			nm.InjectEvent()
		}
		if lb.MagicConn() != nil {
			if err := lb.DebugRebind(); err != nil {
				http.Error(w, err.Error(), http.StatusInternalServerError)
				return
			}
		}
		w.WriteHeader(http.StatusOK)
	})
}

// triggerLocalRebind calls the in-process localapi rebind hook on lc.
func triggerLocalRebind(ctx context.Context, lc *local.Client) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://local-tailscaled.sock/localapi/v0/"+localRebindPath, nil)
	if err != nil {
		return err
	}
	resp, err := lc.DoLocalRequest(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return fmt.Errorf("localapi rebind status %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return nil
}

// androidIfaces holds the interface snapshot reported by Android's
// ConnectivityManager so netmon.RegisterInterfaceGetter sees real interface
// transitions without needing netlink_route_socket.
var androidIfaces struct {
	mu           sync.RWMutex
	raw          string
	defaultIface string
	list         []netmon.Interface
}

func fallbackAndroidIfaces() []netmon.Interface {
	_, ipNet, _ := net.ParseCIDR("192.0.2.2/24")
	ipNet.IP = net.ParseIP("192.0.2.2")
	return []netmon.Interface{{
		Interface: &net.Interface{
			Index: 1,
			MTU:   1500,
			Name:  "wlan0",
			Flags: net.FlagUp | net.FlagRunning | net.FlagMulticast,
		},
		AltAddrs: []net.Addr{ipNet},
	}}
}

// parseAndroidIfaces parses "wlan0=192.168.1.10/24;rmnet0=10.0.0.2/32" into
// netmon interfaces. Multiple addresses on the same interface name are grouped
// under one netmon.Interface.
func parseAndroidIfaces(raw string) ([]netmon.Interface, string) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil, ""
	}
	var order []string
	byName := make(map[string][]net.Addr)
	for _, part := range strings.Split(raw, ";") {
		kv := strings.SplitN(strings.TrimSpace(part), "=", 2)
		if len(kv) != 2 {
			continue
		}
		name := strings.TrimSpace(kv[0])
		cidr := strings.TrimSpace(kv[1])
		if name == "" || cidr == "" {
			continue
		}
		ip, ipNet, err := net.ParseCIDR(cidr)
		if err != nil || ip.IsLoopback() || ip.IsUnspecified() {
			continue
		}
		ipNet.IP = ip
		if _, exists := byName[name]; !exists {
			order = append(order, name)
		}
		byName[name] = append(byName[name], ipNet)
	}
	if len(order) == 0 {
		return nil, ""
	}
	out := make([]netmon.Interface, 0, len(order))
	for i, name := range order {
		out = append(out, netmon.Interface{
			Interface: &net.Interface{
				Index: i + 1,
				MTU:   1500,
				Name:  name,
				Flags: net.FlagUp | net.FlagRunning | net.FlagMulticast,
			},
			AltAddrs: byName[name],
		})
	}
	return out, order[0]
}

// updateAndroidIfaces replaces the cached interface list and default route
// interface. It reports whether the snapshot changed.
func updateAndroidIfaces(raw, defaultIface string) bool {
	parsed, first := parseAndroidIfaces(raw)
	defaultIface = strings.TrimSpace(defaultIface)
	if defaultIface == "" {
		if first != "" {
			defaultIface = first
		} else {
			defaultIface = "wlan0"
		}
	}
	if len(parsed) == 0 {
		parsed = fallbackAndroidIfaces()
	}

	androidIfaces.mu.Lock()
	changed := androidIfaces.raw != raw || androidIfaces.defaultIface != defaultIface || len(androidIfaces.list) == 0
	androidIfaces.raw = raw
	androidIfaces.defaultIface = defaultIface
	androidIfaces.list = parsed
	androidIfaces.mu.Unlock()

	setDefaultRouteInterface(defaultIface)
	return changed
}

func currentAndroidIfaces() ([]netmon.Interface, error) {
	androidIfaces.mu.RLock()
	list := androidIfaces.list
	androidIfaces.mu.RUnlock()
	if len(list) == 0 {
		return fallbackAndroidIfaces(), nil
	}
	// Return a shallow copy of the slice so callers cannot mutate shared storage.
	out := make([]netmon.Interface, len(list))
	copy(out, list)
	return out, nil
}

// networkManager tracks the host network state reported by Android and
// coordinates rate-limited Tailscale rebinds.
type networkManager struct {
	mu         sync.Mutex
	online     atomic.Bool
	rebindFn   func(context.Context) error
	now        func() time.Time
	cooldown   time.Duration
	lastRebind time.Time
}

func newNetworkManager(now func() time.Time) *networkManager {
	if now == nil {
		now = time.Now
	}
	m := &networkManager{
		now:      now,
		cooldown: rebindCooldown,
	}
	// Assume online until Android explicitly reports offline, so the watchdog
	// still works if running outside Android or before the first callback.
	m.online.Store(true)
	return m
}

func (m *networkManager) setRebind(fn func(context.Context) error) {
	m.mu.Lock()
	m.rebindFn = fn
	m.mu.Unlock()
}

func (m *networkManager) isOnline() bool {
	return m.online.Load()
}

// rebind triggers a Tailscale link-change/rebind if one has not already run
// within the cooldown window. Returns (true, err) when rebindFn ran.
func (m *networkManager) rebind(ctx context.Context, reason string) (bool, error) {
	m.mu.Lock()
	fn := m.rebindFn
	if fn == nil {
		m.mu.Unlock()
		return false, nil
	}
	now := m.now()
	if !m.lastRebind.IsZero() && now.Sub(m.lastRebind) < m.cooldown {
		m.mu.Unlock()
		return false, nil
	}
	m.lastRebind = now
	m.mu.Unlock()

	log.Printf("[Network] Triggering Tailscale rebind (reason=%s)", reason)
	if err := fn(ctx); err != nil {
		log.Printf("[Network] Tailscale rebind failed: %v", err)
		return true, err
	}
	return true, nil
}

// applyUpdate records Android's network snapshot and rebinds when the device
// is online and either interfaces changed or the transition came back online.
func (m *networkManager) applyUpdate(ctx context.Context, ifaces, defaultIface string, online bool, reason string) (bool, error) {
	wasOnline := m.online.Swap(online)
	changed := updateAndroidIfaces(ifaces, defaultIface)
	if reason == "" {
		reason = "android_network_change"
	}
	if !online {
		if wasOnline {
			log.Printf("[Network] Host network offline (%s)", reason)
		}
		return false, nil
	}
	if !wasOnline {
		log.Printf("[Network] Host network back online (%s, default=%s)", reason, defaultIface)
	}
	// Rebind on any online update from Android (even if the interface IP looks
	// identical, e.g. Wi-Fi AP roam or NAT table reset) subject to cooldown.
	if changed || !wasOnline || reason != "" {
		return m.rebind(ctx, reason)
	}
	return false, nil
}
