package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"time"

	netproxy "golang.org/x/net/proxy"
)

func upstreamProxyAddress(raw string) (string, error) {
	if raw == "" {
		return "", nil
	}
	u, err := url.Parse(raw)
	if err == nil && u.Scheme == "socks5" && u.User == nil && u.Path == "" &&
		u.RawQuery == "" && !u.ForceQuery && u.Fragment == "" {
		ip, ipErr := netip.ParseAddr(u.Hostname())
		port, portErr := strconv.Atoi(u.Port())
		if ipErr == nil && ip.IsLoopback() && ip.Zone() == "" && portErr == nil && port > 0 && port <= 65535 {
			return u.Host, nil
		}
	}
	return "", errors.New("upstream.proxy_url must be socks5://<loopback-IP>:<port> without credentials, path, query or fragment")
}

// The SSH relay changes only provider API egress. Resolve and validate here,
// then send a pinned public IP to SOCKS so the relay cannot re-resolve a host
// into private infrastructure. Never fall back to the rejected direct route.
func upstreamEgressDialContext(
	proxyURL string,
	direct func(context.Context, string, string) (net.Conn, error),
) func(context.Context, string, string) (net.Conn, error) {
	address, err := upstreamProxyAddress(proxyURL)
	if err == nil && address == "" {
		return direct
	}
	var dialer netproxy.ContextDialer
	if err == nil {
		var proxy netproxy.Dialer
		proxy, err = netproxy.SOCKS5("tcp", address, nil, &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second})
		if err == nil {
			var ok bool
			dialer, ok = proxy.(netproxy.ContextDialer)
			if !ok {
				err = errors.New("provider relay must support cancellation")
			}
		}
	}
	// Startup validates configuration, but direct constructor users must also
	// fail closed rather than silently bypass an invalid configured relay.
	if err != nil {
		return func(context.Context, string, string) (net.Conn, error) { return nil, err }
	}
	dial := managedProviderDialContext(net.DefaultResolver.LookupNetIP, dialer.DialContext)
	return func(ctx context.Context, network, target string) (net.Conn, error) {
		ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		return dial(ctx, network, target)
	}
}
