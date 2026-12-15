package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"
)

func TestManagedProviderRejectsNonPublicAddressSpace(t *testing.T) {
	for _, value := range []string{
		"0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.169.254",
		"172.16.0.1", "192.168.0.1", "192.0.0.8", "192.0.2.1", "198.18.0.1",
		"198.51.100.1", "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
		"::", "::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "fc00::1", "fe80::1",
		"fe80::1%eth0", "ff02::1", "64:ff9b::a00:1", "2001:db8::1", "2002:7f00:1::",
	} {
		if managedProviderPublicAddress(netip.MustParseAddr(value)) {
			t.Errorf("nonpublic address permitted: %s", value)
		}
	}
	for _, value := range []string{"8.8.8.8", "1.1.1.1", "2606:4700:4700::1111", "::ffff:8.8.8.8"} {
		if !managedProviderPublicAddress(netip.MustParseAddr(value)) {
			t.Errorf("public address blocked: %s", value)
		}
	}
}

func TestManagedProviderPinsDNSAndRejectsMixedOrReboundAnswers(t *testing.T) {
	answers := []netip.Addr{netip.MustParseAddr("8.8.8.8")}
	var dialed string
	lookup := func(context.Context, string, string) ([]netip.Addr, error) { return answers, nil }
	dial := managedProviderDialContext(lookup, func(_ context.Context, _ string, address string) (net.Conn, error) {
		dialed = address
		left, right := net.Pipe()
		_ = right.Close()
		return left, nil
	})
	connection, err := dial(t.Context(), "tcp", "provider.example:8080")
	if err != nil {
		t.Fatal(err)
	}
	_ = connection.Close()
	if dialed != "8.8.8.8:8080" {
		t.Fatalf("dial did not pin approved address: %s", dialed)
	}
	for _, ips := range [][]netip.Addr{
		{netip.MustParseAddr("127.0.0.1")},
		{netip.MustParseAddr("8.8.8.8"), netip.MustParseAddr("10.0.0.1")},
		nil,
	} {
		answers, dialed = ips, ""
		if _, err := dial(t.Context(), "tcp", "provider.example:8080"); !errors.Is(err, errManagedProviderEgress) || dialed != "" {
			t.Fatalf("mixed/rebound/empty resolution reached a socket: dialed=%q err=%v", dialed, err)
		}
	}
}

func TestManagedProviderEndpointAndRedirectRules(t *testing.T) {
	for _, endpoint := range []string{
		"file:///etc/passwd", "http://user:password@8.8.8.8", "https://8.8.8.8?password=secret",
		"https://8.8.8.8?", "https://8.8.8.8/#fragment", "http://127.0.0.1", "http://[::1]",
		"http://8.8.8.8:0", "http://8.8.8.8:65536", "http://[fe80::1%25eth0]",
	} {
		if err := ValidateManagedProviderEndpoint(endpoint); err == nil {
			t.Error("invalid or nonpublic managed endpoint accepted")
		}
	}
	if err := ValidateManagedProviderEndpoint("https://8.8.8.8:443/catalog"); err != nil {
		t.Fatalf("valid public literal endpoint rejected: %v", err)
	}
	original, _ := http.NewRequest(http.MethodGet, "https://provider.example/player_api.php?password=private", nil)
	for _, destination := range []string{
		"https://other.example/player_api.php?password=private", "http://provider.example/player_api.php",
		"https://provider.example:8443/player_api.php", "https://user:password@provider.example/api",
	} {
		target, _ := http.NewRequest(http.MethodGet, destination, nil)
		if err := managedProviderRedirect(target, []*http.Request{original}); err == nil {
			t.Error("cross-origin or credential-bearing redirect was allowed")
		}
	}
	target, _ := http.NewRequest(http.MethodGet, "https://provider.example/api?password=private", nil)
	if err := managedProviderRedirect(target, []*http.Request{original}); err != nil {
		t.Fatalf("same-origin redirect blocked: %v", err)
	}
}

func TestManagedXtreamClientCannotReachLoopbackEvenWithProxyEnvironment(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("managed provider request reached loopback")
	}))
	defer server.Close()
	t.Setenv("HTTP_PROXY", server.URL)
	client := managedXtreamHTTPClient("")
	defer client.CloseIdleConnections()
	if client.Transport.(*http.Transport).Proxy != nil {
		t.Fatal("managed transport inherited an environment proxy")
	}
	if _, err := client.Get(server.URL); err == nil {
		t.Fatal("loopback request succeeded")
	}
}
