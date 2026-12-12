package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"sort"
)

// PersistedState is everything that survives a restart. There is no static
// or admin credential in it: the only way to reach /mcp is a token issued
// through the pairing-code flow, so revoking all tokens revokes all access.
type PersistedState struct {
	Clients map[string]OAuthClient `json:"clients"`
	Tokens  map[string]TokenRecord `json:"tokens"`
	// Pairing is the wrong-code count and lockout, kept so that a restart
	// does not hand a guesser a fresh set of attempts.
	Pairing *pairingState `json:"pairing,omitempty"`
}

type OAuthClient struct {
	ClientID string `json:"client_id"`
	// ClientSecret is sent to the client once, in the registration answer.
	// What is stored is ClientSecretHash; a state file written by an earlier
	// version still has the secret here until it is loaded.
	ClientSecret     string `json:"client_secret,omitempty"`
	ClientSecretHash string `json:"client_secret_hash,omitempty"`
	// SecretRequired is set for clients registered since the token endpoint
	// started checking client_secret. Older confidential clients were never
	// asked for theirs, so for them it is checked only when it is sent.
	SecretRequired          bool     `json:"secret_required,omitempty"`
	ClientName              string   `json:"client_name"`
	RedirectURIs            []string `json:"redirect_uris"`
	GrantTypes              []string `json:"grant_types"`
	ResponseTypes           []string `json:"response_types"`
	TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
	CreatedAt               int64    `json:"created_at"`
}

// TokenRecord is one access token and the refresh token issued with it.
// Neither token is stored: the record is filed under the hash of the access
// token and holds the hash of the refresh token (see tokenHash). Times are
// Unix milliseconds.
type TokenRecord struct {
	ClientID string `json:"client_id"`
	Scope    string `json:"scope"`
	// RefreshToken is only read from state files written before tokens were
	// hashed. Loading moves it to RefreshHash.
	RefreshToken string `json:"refresh_token,omitempty"`
	RefreshHash  string `json:"refresh_hash,omitempty"`
	// ExpiresAt is when the access token stops working.
	ExpiresAt int64 `json:"expires_at"`
	// RefreshExpiresAt is when the refresh token stops working if it is
	// never used. Records written before refresh tokens expired have none
	// and are given one when they are loaded.
	RefreshExpiresAt int64 `json:"refresh_expires_at,omitempty"`
	// RefreshRetiredAt is set once the refresh token has been exchanged for
	// a new pair: it keeps working until this time, then no longer.
	RefreshRetiredAt int64 `json:"refresh_retired_at,omitempty"`
}

func (a *App) loadState() {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.readStateLocked()
	if a.state.Clients == nil {
		a.state.Clients = make(map[string]OAuthClient)
	}
	if a.state.Tokens == nil {
		a.state.Tokens = make(map[string]TokenRecord)
	}
	a.hashStoredSecretsLocked()
	a.restorePairingLocked()
	a.adoptLegacyTokensLocked(a.now())
	a.purgeTokensLocked(a.now())
	a.pruneUnlinkedLocked("")
	// Rewriting on load also drops fields older versions stored, and replaces
	// tokens an older version stored in the clear with their hashes.
	if err := a.saveStateLocked(); err != nil {
		log.Printf("[State] Could not write the state file: %v", err)
	}
}

// readStateLocked reads the state file into a.state. A file that is there
// but cannot be used is never overwritten: it is moved aside, so whatever
// can be recovered from it still can, and the server starts with no clients.
// If it cannot even be moved, nothing is written for this run. The caller
// holds a.mu.
func (a *App) readStateLocked() {
	raw, err := os.ReadFile(a.statePath)
	if errors.Is(err, os.ErrNotExist) {
		return
	}
	if err == nil {
		if len(bytes.TrimSpace(raw)) == 0 {
			// Nothing was ever written to it; there is nothing to keep.
			return
		}
		var st PersistedState
		if err = json.Unmarshal(raw, &st); err == nil {
			a.state = st
			return
		}
	}
	aside := fmt.Sprintf("%s.unreadable-%d", a.statePath, a.now().UnixMilli())
	if mvErr := os.Rename(a.statePath, aside); mvErr != nil {
		a.stateReadOnly = true
		log.Printf("[State] The state file cannot be read (%v) or moved aside (%v). Paired clients are not loaded and nothing will be saved until this is fixed.", err, mvErr)
		return
	}
	log.Printf("[State] The state file could not be read (%v). It was kept as %s; clients have to be paired again.", err, filepath.Base(aside))
}

// pruneUnlinkedLocked keeps at most maxUnlinkedClients registrations that
// hold neither a token nor a pending authorization code, dropping the oldest
// first. A paired client is never touched, and keep (the registration being
// answered right now) is spared as well, so a new client can always register.
// The caller holds a.mu.
func (a *App) pruneUnlinkedLocked(keep string) int {
	linked := a.connectedLocked()
	a.expireDevicesLocked(a.now())
	for _, g := range a.devices {
		linked[g.clientID] = true
	}
	for _, rec := range a.authCodes {
		linked[rec.ClientID] = true
	}
	var unlinked []OAuthClient
	for id, c := range a.state.Clients {
		if !linked[id] {
			unlinked = append(unlinked, c)
		}
	}
	excess := len(unlinked) - maxUnlinkedClients
	if excess <= 0 {
		return 0
	}
	sort.Slice(unlinked, func(i, j int) bool {
		if (unlinked[i].ClientID == keep) != (unlinked[j].ClientID == keep) {
			return unlinked[j].ClientID == keep
		}
		if unlinked[i].CreatedAt != unlinked[j].CreatedAt {
			return unlinked[i].CreatedAt < unlinked[j].CreatedAt
		}
		return unlinked[i].ClientID < unlinked[j].ClientID
	})
	for _, c := range unlinked[:excess] {
		delete(a.state.Clients, c.ClientID)
	}
	return excess
}

// errStateReadOnly is returned while an unusable state file is still in
// place (see readStateLocked).
var errStateReadOnly = errors.New("state file is unreadable and was left untouched")

// saveStateLocked writes the state through a temporary file, so a process
// killed mid-write cannot leave a truncated state behind. The file is synced
// before it replaces the old one and the directory after, so a power loss
// right after a pairing cannot bring back the state from before it, or an
// empty file under the right name.
func (a *App) saveStateLocked() error {
	if a.stateReadOnly {
		return errStateReadOnly
	}
	b, err := json.MarshalIndent(a.state, "", "  ")
	if err != nil {
		return err
	}
	tmp := a.statePath + ".tmp"
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, a.statePath); err != nil {
		return err
	}
	// Not every filesystem lets a directory be synced; the rename has
	// happened either way.
	if dir, err := os.Open(filepath.Dir(a.statePath)); err == nil {
		_ = dir.Sync()
		_ = dir.Close()
	}
	return nil
}
