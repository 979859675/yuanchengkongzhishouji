package main

import "strings"

// The two scopes DroidPod knows. Reading covers the screen tree, screenshots,
// app list and notifications; control covers everything that changes
// something on the phone (taps, typing, opening apps and links, replies).
// Control includes reading: an agent cannot act on a screen it cannot see.
const (
	scopeRead    = "phone:read"
	scopeControl = "phone:control"
	scopeFull    = scopeRead + " " + scopeControl
)

// normalizeScope turns a requested scope into what DroidPod will grant and
// show on the consent page. Values it does not know are dropped. A request
// that names neither scope gets full access, which is what a client that
// sends no scope has always been given.
func normalizeScope(raw string) string {
	read, control := false, false
	for _, s := range strings.Fields(raw) {
		switch s {
		case scopeRead:
			read = true
		case scopeControl:
			control = true
		}
	}
	if control || !read {
		return scopeFull
	}
	return scopeRead
}

// scopeAllowsControl reports whether a token with this stored scope may use
// the tools that change something. Tokens issued before scopes were enforced
// carry whatever the client asked for, so the stored value is normalized the
// same way a new request is.
func scopeAllowsControl(stored string) bool {
	return normalizeScope(stored) == scopeFull
}
