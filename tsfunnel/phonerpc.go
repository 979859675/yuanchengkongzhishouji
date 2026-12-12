package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"time"
)

const (
	// phoneBudgetMs is the longest the Android side lets one RPC run
	// (BridgeService.MAX_BUDGET_MS). The HTTP client waits 5 seconds longer, so
	// a wait or scroll loop that runs out of budget still gets to report its
	// own structured result instead of being cut off by a transport timeout.
	phoneBudgetMs   = 15000
	phoneRPCTimeout = (phoneBudgetMs + 5000) * time.Millisecond
)

// The outcome contract of every tool that changes something on the phone.
const (
	outcomeSent    = "sent"     // delivered once
	outcomeNotSent = "not_sent" // rejected before delivery; safe to retry once the cause is fixed
	outcomeUnknown = "unknown"  // may have been delivered; inspect before retrying
)

// phoneError is a failed phone RPC, classified by whether the input could
// have reached the device.
type phoneError struct {
	Outcome string
	Code    string
	Msg     string
}

func (e *phoneError) Error() string { return e.Msg }

// transportError classifies a failure to reach the Android bridge. A refused
// or failed connect means the request never left; anything after that
// (timeout, EOF, cancellation) leaves the action's fate open.
func transportError(err error) *phoneError {
	var op *net.OpError
	if errors.As(err, &op) && op.Op == "dial" {
		return &phoneError{outcomeNotSent, "bridge_unreachable", "phone bridge unreachable: " + err.Error()}
	}
	code := "bridge_interrupted"
	var ne net.Error
	switch {
	case errors.Is(err, context.Canceled):
		code = "request_cancelled"
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &ne) && ne.Timeout():
		code = "bridge_timeout"
	}
	return &phoneError{outcomeUnknown, code, "phone bridge did not answer: " + err.Error()}
}

func (a *App) callPhoneRPC(ctx context.Context, action string, params map[string]any) (json.RawMessage, error) {
	return a.callPhoneRPCWithMeta(ctx, action, params, rpcCaller{}, 0)
}

// linkPhoneError classifies a failed call over the local link. Whatever
// failed before the bridge proved that it holds the link secret never
// carried the request, so it is not_sent whatever the cause.
func linkPhoneError(le *linkError) *phoneError {
	switch {
	case errors.Is(le, errLinkNotConfigured), errors.Is(le, errLinkUnverified), errors.Is(le, errLinkRefused):
		return &phoneError{outcomeNotSent, "bridge_unverified", "the phone bridge did not prove it is the DroidPod app; nothing was sent"}
	case errors.Is(le, errLinkBadAnswer):
		return &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
	}
	pe := transportError(le.err)
	if !le.sent {
		pe.Outcome = outcomeNotSent
		if pe.Code != "request_cancelled" {
			pe.Code = "bridge_unreachable"
		}
	}
	return pe
}

// callPhoneRPCWithMeta also tells the phone who is calling: the name is for
// the on-screen indicator, the id is what the phone keys a client's own
// state by (an operation_id belongs to the client that chose it).
func (a *App) callPhoneRPCWithMeta(ctx context.Context, action string, params map[string]any, caller rpcCaller, leaseTTLMs int64) (json.RawMessage, error) {
	if params == nil {
		params = map[string]any{}
	}
	reqBody := map[string]any{
		"action":      action,
		"params":      params,
		"deadline_ms": phoneBudgetMs,
	}
	if caller.ClientID != "" {
		reqBody["caller_name"] = caller.displayName()
		reqBody["caller_id"] = caller.ClientID
	}
	if leaseTTLMs > 0 {
		reqBody["lease_ttl_ms"] = leaseTTLMs
	}
	payload, _ := json.Marshal(reqBody)
	_, body, lerr := a.link.call(ctx, a.httpClient, a.localRPCURL, http.MethodPost, payload)
	if lerr != nil {
		return nil, linkPhoneError(lerr)
	}
	var rpcResp struct {
		OK        bool            `json:"ok"`
		Result    json.RawMessage `json:"result"`
		Error     string          `json:"error"`
		ErrorCode string          `json:"error_code"`
	}
	if err := json.Unmarshal(body, &rpcResp); err != nil {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
	}
	if !rpcResp.OK {
		// The bridge only answers ok:false for requests it refused to run.
		if rpcResp.Error == "" {
			rpcResp.Error = "phone bridge refused the request"
		}
		if rpcResp.ErrorCode == "" {
			rpcResp.ErrorCode = "bridge_error"
		}
		return nil, &phoneError{outcomeNotSent, rpcResp.ErrorCode, rpcResp.Error}
	}
	return rpcResp.Result, nil
}
