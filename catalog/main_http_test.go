package main

import (
	"bufio"
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestRoutesReturnRequestDiagnosticsAndCodedMuxErrors(t *testing.T) {
	handler := (&Service{}).Routes()
	request := httptest.NewRequest(http.MethodPost, "/healthz", nil)
	request.Header.Set(requestIDHeader, "client-request-123")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusMethodNotAllowed ||
		response.Header().Get("Allow") == "" ||
		response.Header().Get(requestIDHeader) != "client-request-123" ||
		response.Header().Get("Server-Timing") == "" ||
		response.Body.String() != "{\"error\":\"method not allowed\",\"code\":\"method_not_allowed\"}\n" {
		t.Fatalf("method response=%d headers=%v body=%q", response.Code, response.Header(), response.Body.String())
	}

	missing := httptest.NewRecorder()
	handler.ServeHTTP(missing, httptest.NewRequest(http.MethodGet, "/missing", nil))
	if missing.Code != http.StatusNotFound || missing.Header().Get(requestIDHeader) == "" ||
		missing.Header().Get("Server-Timing") == "" ||
		missing.Body.String() != "{\"error\":\"not found\",\"code\":\"not_found\"}\n" {
		t.Fatalf("missing response=%d headers=%v body=%q", missing.Code, missing.Header(), missing.Body.String())
	}

	canceledContext, cancel := context.WithCancel(context.Background())
	cancel()
	unavailable := httptest.NewRecorder()
	handler.ServeHTTP(unavailable, httptest.NewRequest(http.MethodGet, "/healthz", nil).WithContext(canceledContext))
	if unavailable.Code != http.StatusServiceUnavailable || unavailable.Header().Get("Retry-After") != "1" ||
		unavailable.Body.String() != "{\"error\":\"context canceled\",\"code\":\"temporarily_unavailable\"}\n" {
		t.Fatalf("unavailable response=%d headers=%v body=%q", unavailable.Code, unavailable.Header(), unavailable.Body.String())
	}
}

type capabilityResponseWriter struct {
	header       http.Header
	body         bytes.Buffer
	status       int
	flushed      bool
	pushedTarget string
	readFrom     bool
	hijackPeer   net.Conn
}

func (w *capabilityResponseWriter) Header() http.Header {
	if w.header == nil {
		w.header = make(http.Header)
	}
	return w.header
}

func (w *capabilityResponseWriter) WriteHeader(status int) {
	w.status = status
}

func (w *capabilityResponseWriter) Write(data []byte) (int, error) {
	return w.body.Write(data)
}

func (w *capabilityResponseWriter) FlushError() error {
	w.flushed = true
	return nil
}

func (w *capabilityResponseWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	server, peer := net.Pipe()
	w.hijackPeer = peer
	buffer := bufio.NewReadWriter(bufio.NewReader(server), bufio.NewWriter(server))
	return server, buffer, nil
}

func (w *capabilityResponseWriter) Push(target string, _ *http.PushOptions) error {
	w.pushedTarget = target
	return nil
}

func (w *capabilityResponseWriter) ReadFrom(reader io.Reader) (int64, error) {
	w.readFrom = true
	return io.Copy(&w.body, reader)
}

func TestStatusWriterPreservesOptionalResponseCapabilities(t *testing.T) {
	underlying := &capabilityResponseWriter{}
	writer := &statusWriter{ResponseWriter: underlying, status: http.StatusOK}
	if writer.Unwrap() != underlying {
		t.Fatal("status writer did not unwrap to the server response writer")
	}
	if err := http.NewResponseController(writer).Flush(); err != nil {
		t.Fatal(err)
	}
	if !underlying.flushed || !writer.wroteHeader || writer.status != http.StatusOK {
		t.Fatalf("flush state = flushed:%t wrote:%t status:%d", underlying.flushed, writer.wroteHeader, writer.status)
	}
	if _, ok := any(writer).(http.Flusher); !ok {
		t.Fatal("status writer no longer exposes http.Flusher")
	}
	if err := writer.Push("/asset", nil); err != nil || underlying.pushedTarget != "/asset" {
		t.Fatalf("push = target:%q error:%v", underlying.pushedTarget, err)
	}
	if _, err := writer.ReadFrom(strings.NewReader("streamed")); err != nil ||
		!underlying.readFrom || underlying.body.String() != "streamed" {
		t.Fatalf("ReadFrom = delegated:%t body:%q error:%v", underlying.readFrom, underlying.body.String(), err)
	}
	connection, _, err := http.NewResponseController(writer).Hijack()
	if err != nil {
		t.Fatal(err)
	}
	_ = connection.Close()
	_ = underlying.hijackPeer.Close()
}
