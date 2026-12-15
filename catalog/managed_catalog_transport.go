package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/providernet"
)

var errManagedProviderEgress = errors.New("managed provider destination is unavailable or not permitted")

func managedProviderPublicAddress(address netip.Addr) bool {
	return providernet.PublicAddress(address)
}

func validateManagedProviderURL(raw string, allowQuery bool) (*url.URL, error) {
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Hostname() == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") ||
		parsed.User != nil || parsed.Fragment != "" || (!allowQuery && (parsed.RawQuery != "" || parsed.ForceQuery)) ||
		strings.TrimSpace(raw) != raw || strings.Contains(parsed.Hostname(), "%") {
		return nil, ErrManagedCatalogProviderInvalid
	}
	if port := parsed.Port(); port != "" {
		number, err := strconv.Atoi(port)
		if err != nil || number < 1 || number > 65535 {
			return nil, ErrManagedCatalogProviderInvalid
		}
	}
	return parsed, nil
}

// ValidateManagedProviderEndpoint checks configuration before allocating a
// tenant. Dialing independently repeats the DNS check to prevent rebinding.
func ValidateManagedProviderEndpoint(raw string) error {
	endpoint, err := validateManagedProviderURL(raw, false)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_, err = managedProviderAddresses(ctx, net.DefaultResolver.LookupNetIP, endpoint.Hostname())
	return err
}

type managedProviderLookup func(context.Context, string, string) ([]netip.Addr, error)

func managedProviderAddresses(ctx context.Context, lookup managedProviderLookup, host string) ([]netip.Addr, error) {
	if literal, err := netip.ParseAddr(host); err == nil {
		if !managedProviderPublicAddress(literal) {
			return nil, errManagedProviderEgress
		}
		return []netip.Addr{literal.Unmap()}, nil
	}
	addresses, err := lookup(ctx, "ip", host)
	if err != nil || len(addresses) == 0 {
		return nil, errManagedProviderEgress
	}
	// Reject mixed answers rather than choosing only a public result. The host
	// must never be able to alternate between a public and internal endpoint.
	for _, address := range addresses {
		if !managedProviderPublicAddress(address) {
			return nil, errManagedProviderEgress
		}
	}
	return addresses, nil
}

func managedProviderDialContext(
	lookup managedProviderLookup,
	dial func(context.Context, string, string) (net.Conn, error),
) func(context.Context, string, string) (net.Conn, error) {
	return func(ctx context.Context, network, address string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(address)
		if err != nil {
			return nil, errManagedProviderEgress
		}
		addresses, err := managedProviderAddresses(ctx, lookup, host)
		if err != nil {
			return nil, err
		}
		for _, ip := range addresses {
			// Pin the approved numeric address. Passing the original hostname to
			// a second resolver would allow DNS to change after validation.
			connection, err := dial(ctx, network, net.JoinHostPort(ip.Unmap().String(), port))
			if err == nil {
				return connection, nil
			}
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
		}
		return nil, errManagedProviderEgress
	}
}

func managedProviderRedirect(request *http.Request, via []*http.Request) error {
	if len(via) == 0 || len(via) >= 5 {
		return errManagedProviderEgress
	}
	if _, err := validateManagedProviderURL(request.URL.String(), true); err != nil {
		return errManagedProviderEgress
	}
	first := via[0].URL
	// Xtream sends credentials in URL query parameters. Dropping Authorization
	// alone is insufficient; never follow a redirect to a different origin.
	if !strings.EqualFold(request.URL.Scheme, first.Scheme) || !strings.EqualFold(request.URL.Host, first.Host) {
		return errManagedProviderEgress
	}
	return nil
}

func managedXtreamHTTPClient(proxyURL string) *http.Client {
	dialer := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
	transport := &http.Transport{
		// ProxyFromEnvironment is deliberately omitted: proxy dialing could
		// bypass the destination-address policy enforced below.
		DialContext:       managedProviderDialContext(net.DefaultResolver.LookupNetIP, upstreamEgressDialContext(proxyURL, dialer.DialContext)),
		ForceAttemptHTTP2: true, MaxIdleConns: 16, MaxIdleConnsPerHost: 8, MaxConnsPerHost: 8,
		IdleConnTimeout: 90 * time.Second, TLSHandshakeTimeout: 10 * time.Second,
		ResponseHeaderTimeout: 45 * time.Second, ExpectContinueTimeout: time.Second,
	}
	return &http.Client{Transport: transport, Timeout: 10 * time.Minute, CheckRedirect: managedProviderRedirect}
}
