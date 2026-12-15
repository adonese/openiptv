package webapp

import (
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"

	"golang.org/x/net/html"
)

func renderSegmentPlayer(t *testing.T, player PlayerView) string {
	t.Helper()
	renderer, err := NewRenderer()
	if err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(http.MethodGet, "http://web.test/watch/episode", nil)
	request.Header.Set("HX-Request", "true")
	response := httptest.NewRecorder()
	if err := renderer.Render(response, request, "player", PageData{Title: "Player", Player: &player}); err != nil {
		t.Fatal(err)
	}
	return response.Body.String()
}

func segmentElements(t *testing.T, body string) []map[string]string {
	t.Helper()
	document, err := html.Parse(strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	var markers []map[string]string
	var scripts, buttons int
	var visit func(*html.Node)
	visit = func(node *html.Node) {
		if node.Type == html.ElementNode {
			attrs := make(map[string]string, len(node.Attr))
			for _, attr := range node.Attr {
				attrs[attr.Key] = attr.Val
				if strings.HasPrefix(attr.Key, "on") {
					t.Errorf("executable HTML attribute %q", attr.Key)
				}
			}
			if _, ok := attrs["data-segment-marker"]; ok {
				markers = append(markers, attrs)
				if _, hidden := attrs["hidden"]; !hidden || node.Data != "span" {
					t.Errorf("marker must be a hidden span: %s %+v", node.Data, attrs)
				}
			}
			if _, ok := attrs["data-segment-skip"]; ok {
				buttons++
				if node.Data != "button" || attrs["type"] != "button" {
					t.Errorf("skip control is not a keyboard-accessible native button: %s %+v", node.Data, attrs)
				}
			}
			if node.Data == "script" {
				scripts++
				if !strings.HasPrefix(attrs["src"], "/static/player.js?v=") || node.FirstChild != nil {
					t.Errorf("unexpected or inline script: %+v", attrs)
				}
			}
			if node.Data == "img" || node.Data == "iframe" || node.Data == "svg" {
				t.Errorf("unexpected markup from segment metadata: %s", node.Data)
			}
		}
		for child := node.FirstChild; child != nil; child = child.NextSibling {
			visit(child)
		}
	}
	visit(document)
	if scripts != 1 {
		t.Errorf("player script count = %d, want 1", scripts)
	}
	if (len(markers) > 0 && buttons != 1) || (len(markers) == 0 && buttons != 0) {
		t.Errorf("marker count = %d, button count = %d", len(markers), buttons)
	}
	return markers
}

func TestPlayerTemplateBoundsSegmentsAndEscapesCredits(t *testing.T) {
	types := []string{"INTRO", "RECAP", "OUTRO", "CREDITS", "PREVIEW", "COMMERCIAL"}
	segments := make([]MediaSegment, 4096)
	for i := range segments {
		segments[i] = MediaSegment{
			Type: types[i%len(types)], StartMS: int64(i % len(types) * 1000), EndMS: 90000,
			Attribution: `<img src=x onerror="alert(1)"><script>alert(2)</script>`,
			License:     `<svg onload="alert(3)">ODbL 1.0 + Service Provider Reciprocity`,
		}
	}
	body := renderSegmentPlayer(t, PlayerView{ID: "episode", Kind: ContentEpisode, DurationMS: 60000, Segments: segments})
	markers := segmentElements(t, body)
	if len(markers) != 6 {
		t.Fatalf("marker count = %d, want 6", len(markers))
	}
	for i, marker := range markers {
		if marker["data-start-ms"] != strconv.Itoa(i*1000) || marker["data-end-ms"] != "60000" {
			t.Errorf("marker %d is not sorted and duration-clamped: %+v", i, marker)
		}
	}
	if len(body) > 10000 {
		t.Errorf("unbounded player HTML: %d bytes", len(body))
	}
	for _, want := range []string{"&lt;img", "&lt;script&gt;", "&lt;svg", "ODbL 1.0", "Service Provider Reciprocity", "Segment data credits"} {
		if !strings.Contains(body, want) {
			t.Errorf("missing escaped or attributed text %q", want)
		}
	}
}

func TestPlayerTemplateRejectsMalformedMarkers(t *testing.T) {
	cases := []struct {
		name     string
		segments []MediaSegment
	}{
		{"negative", []MediaSegment{{Type: "INTRO", StartMS: -1, EndMS: 1000}}},
		{"empty", []MediaSegment{{Type: "INTRO", StartMS: 1000, EndMS: 1000}}},
		{"reversed", []MediaSegment{{Type: "INTRO", StartMS: 2000, EndMS: 1000}}},
		{"over 24 hours", []MediaSegment{{Type: "INTRO", StartMS: 0, EndMS: 86400001}}},
		{"overflow sized", []MediaSegment{{Type: "INTRO", StartMS: 0, EndMS: 1<<63 - 1}}},
		{"after duration", []MediaSegment{{Type: "INTRO", StartMS: 60000, EndMS: 70000}}},
		{"unknown type", []MediaSegment{{Type: `INTRO"><script>alert(1)</script>`, StartMS: 0, EndMS: 1000}}},
	}
	for _, test := range cases {
		t.Run(test.name, func(t *testing.T) {
			body := renderSegmentPlayer(t, PlayerView{ID: "episode", Kind: ContentEpisode, DurationMS: 60000, Segments: test.segments})
			if markers := segmentElements(t, body); len(markers) != 0 {
				t.Fatalf("malformed markers rendered: %+v", markers)
			}
			if strings.Contains(body, "player-segment-credits") {
				t.Error("invalid segment metadata rendered credits")
			}
		})
	}
}

func TestPlayerTemplateCapsInputAndSuppressesLiveSegments(t *testing.T) {
	segments := make([]MediaSegment, 33)
	segments[32] = MediaSegment{Type: "INTRO", StartMS: 0, EndMS: 1000}
	body := renderSegmentPlayer(t, PlayerView{ID: "episode", Kind: ContentEpisode, Segments: segments})
	if markers := segmentElements(t, body); len(markers) != 0 {
		t.Fatalf("marker beyond 32-input limit rendered: %+v", markers)
	}
	for _, player := range []PlayerView{
		{ID: "live", Kind: ContentLive},
		{ID: "live", Kind: ContentEpisode, Live: true},
	} {
		player.Segments = segments[32:]
		if markers := segmentElements(t, renderSegmentPlayer(t, player)); len(markers) != 0 {
			t.Errorf("live content exposed skip markers: %+v", markers)
		}
	}
}
