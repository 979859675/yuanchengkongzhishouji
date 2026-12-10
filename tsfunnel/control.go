package main

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"sort"
	"time"
)

// The control API is how the Android app manages this process: it lists the
// connected clients, revokes them, pauses the server and hands over webhook
// deliveries. It listens on loopback only and every request must carry the
// per-launch LOCAL_SECRET, so nothing reachable through the Funnel or the
// tailnet can call it.

const defaultControlAddr = "127.0.0.1:18788"

const (
	pausedMessage     = "DroidPod is paused on the device."
	pausedPageMessage = "DroidPod is currently paused on the phone. Open the DroidPod app and tap Resume to allow connections again."
)

type controlClient struct {
	ClientID   string `json:"client_id"`
	ClientName string `json:"client_name"`
	CreatedAt  int64  `json:"created_at"`
}

type controlStatus struct {
	// ClientCount counts the clients that hold a token. Registering is open to
	// anyone who can reach the Funnel, so a registration alone is not access.
	ClientCount     int             `json:"client_count"`
	TokenCount      int             `json:"token_count"`
	RegisteredCount int             `json:"registered_count"`
	Clients         []controlClient `json:"clients"`
	Paused          bool            `json:"paused"`
	// Webhook is the outcome of recent webhook deliveries, for the app's
	// status line. It holds no URL, secret or notification content.
	Webhook webhookStatus `json:"webhook"`
}

func (a *App) isPaused() bool { return a.paused.Load() }

func (a *App) setPaused(paused bool) {
	if a.paused.Swap(paused) != paused {
		log.Printf("[Control] paused=%v", paused)
	}
}

// connectedLocked returns the ids of the clients that hold at least one
// token. The caller holds a.mu.
func (a *App) connectedLocked() map[string]bool {
	ids := make(map[string]bool)
	for _, t := range a.state.Tokens {
		ids[t.ClientID] = true
	}
	return ids
}

func (a *App) controlStatus() controlStatus {
	a.mu.Lock()
	defer a.mu.Unlock()
	st := controlStatus{
		TokenCount:      len(a.state.Tokens),
		RegisteredCount: len(a.state.Clients),
		Clients:         []controlClient{},
		Paused:          a.isPaused(),
		Webhook:         a.webhooks.snapshot(),
	}
	for id := range a.connectedLocked() {
		c := controlClient{ClientID: id, ClientName: id}
		if rec, ok := a.state.Clients[id]; ok {
			c.CreatedAt = rec.CreatedAt
			if rec.ClientName != "" {
				c.ClientName = rec.ClientName
			}
		}
		st.Clients = append(st.Clients, c)
	}
	sort.Slice(st.Clients, func(i, j int) bool {
		if st.Clients[i].CreatedAt != st.Clients[j].CreatedAt {
			return st.Clients[i].CreatedAt < st.Clients[j].CreatedAt
		}
		return st.Clients[i].ClientID < st.Clients[j].ClientID
	})
	st.ClientCount = len(st.Clients)
	return st
}

// revokeAll drops every client registration, access and refresh token and
// pending authorization code in one step, so nothing issued before the call
// works after it. It reports how many connected clients and tokens were cut
// off; err is set when the empty state could not be written to disk (the
// in-memory state is cleared either way).
func (a *App) revokeAll() (clients, tokens int, err error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	clients = len(a.connectedLocked())
	tokens = len(a.state.Tokens)
	a.state.Clients = make(map[string]OAuthClient)
	a.state.Tokens = make(map[string]TokenRecord)
	a.authCodes = make(map[string]AuthCodeRecord)
	err = a.saveStateLocked()
	return clients, tokens, err
}

func writeControlJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) controlHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/control/status", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		writeControlJSON(w, http.StatusOK, a.controlStatus())
	})
	mux.HandleFunc("/control/revoke_all", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		clients, tokens, err := a.revokeAll()
		log.Printf("[Control] revoke_all: %d clients, %d tokens", clients, tokens)
		if err != nil {
			log.Printf("[Control] revoke_all could not persist state: %v", err)
			writeControlJSON(w, http.StatusInternalServerError, map[string]any{
				"ok": false, "error": "persist_failed", "revoked_clients": clients, "revoked_tokens": tokens,
			})
			return
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "revoked_clients": clients, "revoked_tokens": tokens})
	})
	mux.HandleFunc("/control/pause", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			Paused *bool `json:"paused"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&body); err != nil || body.Paused == nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "paused (boolean) is required"})
			return
		}
		a.setPaused(*body.Paused)
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "paused": a.isPaused()})
	})
	mux.HandleFunc("/control/webhook", a.handleControlWebhook)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "not_found"})
	})

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Fail closed: without a configured secret nothing is allowed.
		got := r.Header.Get("X-Local-Secret")
		if a.localSecret == "" || subtle.ConstantTimeCompare([]byte(got), []byte(a.localSecret)) != 1 {
			writeControlJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "unauthorized"})
			return
		}
		mux.ServeHTTP(w, r)
	})
}

// loopbackAddr rejects a control address that would be reachable from
// anywhere but this device.
func loopbackAddr(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return err
	}
	if ip := net.ParseIP(host); ip == nil || !ip.IsLoopback() {
		return errors.New("LOCAL_CONTROL_ADDR must be a loopback IP address, got " + host)
	}
	return nil
}

// serveControl keeps the control API up for the life of the process. The
// port can still be held for a moment by the instance this one replaces, so
// a failed bind is retried instead of being fatal.
func (a *App) serveControl(addr string) {
	if err := loopbackAddr(addr); err != nil {
		log.Printf("[Control] disabled: %v", err)
		return
	}
	srv := &http.Server{Handler: a.controlHandler(), ReadHeaderTimeout: 5 * time.Second}
	lastErr := ""
	for {
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			if msg := err.Error(); msg != lastErr {
				lastErr = msg
				log.Printf("[Control] listen %s failed, retrying: %v", addr, err)
			}
			time.Sleep(2 * time.Second)
			continue
		}
		log.Printf("CONTROL_LISTENING=%s", addr)
		err = srv.Serve(ln)
		log.Printf("[Control] stopped: %v", err)
		lastErr = ""
		time.Sleep(time.Second)
	}
}
