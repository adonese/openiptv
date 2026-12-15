package webapp

import (
	"strings"
	"testing"
)

func TestHTMXSwapsOnlyRenderedHTMLErrorPages(t *testing.T) {
	script, err := assets.ReadFile("static/app.js")
	if err != nil {
		t.Fatal(err)
	}
	source := string(script)
	for _, contract := range []string{
		`getElementById("flash")?.replaceChildren()`,
		`htmx:beforeSwap`,
		`response.status>=400&&response.status<600`,
		`type.startsWith("text/html")`,
		`!response.getResponseHeader("HX-Redirect")`,
		`event.detail.shouldSwap=true`,
		`event.detail.isError=false`,
	} {
		if !strings.Contains(source, contract) {
			t.Fatalf("app.js is missing HTMX error-swap contract %q", contract)
		}
	}
	base, err := assets.ReadFile("templates/base.html")
	if err != nil {
		t.Fatal(err)
	}
	for _, contract := range []string{`id="flash"`, `aria-live="assertive"`} {
		if !strings.Contains(string(base), contract) {
			t.Fatalf("base template is missing HTMX error surface %q", contract)
		}
	}
}
