package httpapi

import "testing"

func TestEndpointLabelOmitsCredentialBearingURLComponents(t *testing.T) {
	got := endpointLabel("https://provider-user:provider-password@example.test:8443/private/token.m3u?username=user&password=secret#fragment")
	if got != "https://example.test:8443" {
		t.Fatalf("endpoint label = %q", got)
	}
	if got := endpointLabel("not-a-provider-url"); got != "Configured endpoint" {
		t.Fatalf("invalid endpoint label = %q", got)
	}
}
