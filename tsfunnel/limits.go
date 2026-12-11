package main

import (
	"errors"
	"io"
	"net"
	"net/http"
	"sync"
	"time"
)

// Limits for the listener that faces the internet (or the tailnet). Everything
// here can be reached without a token, so each request is bounded in size and
// in how long it may take to arrive.
const (
	// maxTokenBody and maxAuthorizeBody are far above any real OAuth request.
	maxTokenBody     = 64 << 10
	maxAuthorizeBody = 64 << 10
	// maxMCPBody bounds one JSON-RPC request or batch. The largest real
	// payload is the text of phone_type.
	maxMCPBody = 1 << 20
	// publicBodyTimeout is how long a request body may take to arrive.
	publicBodyTimeout = 30 * time.Second
	// publicHeaderTimeout is how long the request line and headers may take.
	publicHeaderTimeout = 10 * time.Second
	// publicIdleTimeout closes keep-alive connections nobody is using. It is
	// longer than the idle timeout of the usual HTTP clients, so it is the
	// client that closes first and no request is lost to the race.
	publicIdleTimeout = 2 * time.Minute
	// maxPublicHeader bounds the request line and headers together.
	maxPublicHeader = 32 << 10
	// maxPublicConns bounds open connections, so that connections alone
	// cannot use up the memory of the phone. Each MCP session holds one
	// long-lived stream; this leaves room for far more than a phone serves.
	maxPublicConns = 256
)

// newPublicServer is the HTTP server for the public listener. It has no
// overall read or write timeout on purpose: GET /mcp is an event stream that
// stays open, and a tool call can take as long as the phone needs. The time
// limits are on the parts a client controls: the headers (here) and the body
// (readBody).
func newPublicServer(h http.Handler) *http.Server {
	return &http.Server{
		Handler:           h,
		ReadHeaderTimeout: publicHeaderTimeout,
		IdleTimeout:       publicIdleTimeout,
		MaxHeaderBytes:    maxPublicHeader,
	}
}

// errBodyTooLarge and errBodyTimeout are the two ways readBody refuses.
var (
	errBodyTooLarge = errors.New("request body too large")
	errBodyTimeout  = errors.New("request body took too long")
)

// readBody reads a request body of at most limit bytes that has to arrive
// within timeout. Once the body is in, the deadline is taken off again: the
// server keeps reading the connection to notice a client that went away, and
// a deadline left in place would end a slow tool call as if the client had.
func readBody(w http.ResponseWriter, r *http.Request, limit int64, timeout time.Duration) ([]byte, error) {
	rc := http.NewResponseController(w)
	timed := timeout > 0 && rc.SetReadDeadline(time.Now().Add(timeout)) == nil
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err == nil {
		if timed {
			_ = rc.SetReadDeadline(time.Time{})
		}
		return raw, nil
	}
	// The connection is not reused after a body that failed to arrive. The
	// expired deadline stays, so the server cannot block again on the rest of
	// that body while it writes the refusal.
	w.Header().Set("Connection", "close")
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		return nil, errBodyTooLarge
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return nil, errBodyTimeout
	}
	return nil, err
}

// bodyErrorStatus maps a readBody error to the HTTP status that reports it.
func bodyErrorStatus(err error) int {
	switch {
	case errors.Is(err, errBodyTooLarge):
		return http.StatusRequestEntityTooLarge
	case errors.Is(err, errBodyTimeout):
		return http.StatusRequestTimeout
	}
	return http.StatusBadRequest
}

// limitListener lets at most n accepted connections be open at once. Further
// connections wait in the listen queue until one closes.
func limitListener(ln net.Listener, n int) net.Listener {
	return &limitedListener{Listener: ln, slots: make(chan struct{}, n), done: make(chan struct{})}
}

type limitedListener struct {
	net.Listener
	slots     chan struct{}
	done      chan struct{}
	closeOnce sync.Once
}

func (l *limitedListener) Accept() (net.Conn, error) {
	select {
	case l.slots <- struct{}{}:
	case <-l.done:
		return nil, net.ErrClosed
	}
	c, err := l.Listener.Accept()
	if err != nil {
		<-l.slots
		return nil, err
	}
	return &limitedConn{Conn: c, release: func() { <-l.slots }}, nil
}

func (l *limitedListener) Close() error {
	l.closeOnce.Do(func() { close(l.done) })
	return l.Listener.Close()
}

type limitedConn struct {
	net.Conn
	once    sync.Once
	release func()
}

func (c *limitedConn) Close() error {
	err := c.Conn.Close()
	c.once.Do(c.release)
	return err
}
