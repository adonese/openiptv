package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"syscall"
)

const (
	upstreamFailureCanceled          = "canceled"
	upstreamFailureConnectionRefused = "connection_refused"
	upstreamFailureConnectionReset   = "connection_reset"
	upstreamFailureDNS               = "dns"
	upstreamFailureHTTPStatus        = "http_status"
	upstreamFailureInvalidResponse   = "invalid_response"
	upstreamFailureRequest           = "request"
	upstreamFailureSubscription      = "subscription"
	upstreamFailureTimeout           = "timeout"
	upstreamFailureTransport         = "transport"
)

// UpstreamError preserves machine-readable failure context without requiring
// callers to parse an error string which may contain credential-bearing URLs.
type UpstreamError struct {
	Action     string
	Kind       string
	StatusCode int
	Err        error
}

func (e *UpstreamError) Error() string {
	if e == nil {
		return "upstream request failed"
	}
	if e.StatusCode != 0 {
		return fmt.Sprintf("upstream %s HTTP %d", e.Action, e.StatusCode)
	}
	if e.Err != nil {
		return "upstream " + e.Action + " " + e.Kind + ": " + e.Err.Error()
	}
	return "upstream " + e.Action + " " + e.Kind
}

func (e *UpstreamError) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Err
}

type UpstreamFailureDetails struct {
	Action     string
	Kind       string
	StatusCode int
}

func upstreamFailureDetails(err error) UpstreamFailureDetails {
	var upstream *UpstreamError
	if errors.As(err, &upstream) {
		return UpstreamFailureDetails{
			Action:     upstream.Action,
			Kind:       upstream.Kind,
			StatusCode: upstream.StatusCode,
		}
	}
	return UpstreamFailureDetails{Kind: classifyUpstreamTransportError(err)}
}

func classifyUpstreamTransportError(err error) string {
	switch {
	case errors.Is(err, context.Canceled):
		return upstreamFailureCanceled
	case errors.Is(err, context.DeadlineExceeded):
		return upstreamFailureTimeout
	case errors.Is(err, syscall.ECONNRESET):
		return upstreamFailureConnectionReset
	case errors.Is(err, syscall.ECONNREFUSED):
		return upstreamFailureConnectionRefused
	}
	var dnsErr *net.DNSError
	if errors.As(err, &dnsErr) {
		return upstreamFailureDNS
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return upstreamFailureTimeout
	}
	return upstreamFailureTransport
}

func wrapUpstreamTransportError(action string, err error) error {
	if err == nil {
		return nil
	}
	return &UpstreamError{
		Action: action,
		Kind:   classifyUpstreamTransportError(err),
		Err:    err,
	}
}

func wrapUpstreamResponseError(action string, err error) error {
	if err == nil {
		return nil
	}
	kind := classifyUpstreamTransportError(err)
	if kind == upstreamFailureTransport {
		kind = upstreamFailureInvalidResponse
	}
	return &UpstreamError{Action: action, Kind: kind, Err: err}
}
