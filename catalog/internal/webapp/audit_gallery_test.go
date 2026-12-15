package webapp

// Audit helper for UI work: renders states the -demo server cannot reach
// (signed-out home, sign-in, device code, empty and error pages) to static HTML
// so a browser tour can screenshot them next to the live demo pages. It is
// skipped unless WEBAPP_GALLERY_DIR is set:
//   WEBAPP_GALLERY_DIR=/tmp/gallery go test ./internal/webapp -run TestLocalGallery
// The pages reference /static/... with the same fingerprints as a demo server
// built from the same tree, so serve them from that origin (e.g. a Playwright
// route on http://127.0.0.1:<port>/__gallery/<name>.html). device.html polls
// /auth/device/poll; block that request or the demo server flips it to "expired".

import (
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestLocalGallery(t *testing.T) {
	dir := os.Getenv("WEBAPP_GALLERY_DIR")
	if dir == "" {
		t.Skip("WEBAPP_GALLERY_DIR not set")
	}
	server := newDemoTestServer(t)
	request := httptest.NewRequest("GET", "/", nil)
	base := func(active, title string) PageData {
		data := server.pageData(request, nil, active, title, "Everything you watch. Nothing in the way.")
		data.PreviewLabel = ""
		return data
	}
	signedIn := func(active, title string) PageData {
		session := server.demoSession
		data := server.pageData(request, &session, active, title, "")
		data.PreviewLabel = ""
		return data
	}
	qr := "data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 29 29'><rect width='29' height='29' fill='white'/><path d='M1 1h7v7H1zM21 1h7v7h-7zM1 21h7v7H1z' fill='black'/><path d='M10 2h2v2h-2zM14 4h3v2h-3zM10 10h9v9h-9zM22 12h3v4h-3zM12 22h6v2h-6zM20 20h3v3h-3zM24 24h3v3h-3z' fill='black'/></svg>"
	pages := map[string]struct {
		page string
		data PageData
	}{}
	add := func(name, page string, data PageData) {
		pages[name] = struct {
			page string
			data PageData
		}{page, data}
	}

	add("signed-out-home", "home", base("home", "Home"))
	signin := base("", "Sign in")
	signin.Canonical = "/favorites"
	add("signin", "signin", signin)
	device := base("", "Sign in with your phone")
	device.Device = &DeviceSignInView{Phase: "pending", Title: "Sign in on your phone", Message: "Scan the code with your phone camera, or open the address below and enter the code.", UserCode: "KQ4M-ZT7P", VerificationURI: "https://auth.openiptv.example/activate", QR: qr, ExpiresAt: time.Now().Add(9 * time.Minute).Unix(), CSRF: "x", ReturnTo: "/"}
	add("device", "device", device)
	expired := base("", "Sign in with your phone")
	expired.Device = &DeviceSignInView{Phase: "expired", Title: "This code has expired", Message: "Get a new code to continue on your phone.", ExpiresAt: time.Now().Add(-time.Minute).Unix(), CSRF: "x", ReturnTo: "/"}
	add("device-expired", "device", expired)
	emptyHome := signedIn("home", "Home")
	add("home-empty", "home", emptyHome)
	homeError := signedIn("home", "Home")
	homeError.Error = "Your provider's catalog is syncing. Please try again shortly."
	add("home-error", "home", homeError)
	missing := signedIn("", "Unavailable")
	add("details-missing", "details", missing)
	player := signedIn("", "Playback unavailable")
	player.Error = "This title is no longer available from your provider."
	add("player-error", "player", player)
	browseEmpty := signedIn("movies", "Movies")
	browseEmpty.Description = "Browse films by title, category, or rating."
	browseEmpty.Query = "zzzz"
	browseEmpty.FindHint = "Search movies"
	browseEmpty.Sort = "provider_order"
	add("browse-empty", "browse", browseEmpty)
	browseError := browseEmpty
	browseError.Query = ""
	browseError.Error = "The catalog is temporarily unavailable. Try again in a moment."
	add("browse-error", "browse", browseError)
	providersEmpty := signedIn("", "Providers")
	add("providers-empty", "providers", providersEmpty)
	guideEmpty := signedIn("guide", "Guide")
	add("guide-empty", "guide", guideEmpty)

	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for name, page := range pages {
		recorder := httptest.NewRecorder()
		if err := server.renderer.Render(recorder, request, page.page, page.data); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if err := os.WriteFile(filepath.Join(dir, name+".html"), recorder.Body.Bytes(), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}
