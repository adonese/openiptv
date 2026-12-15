package main

import (
	"bufio"
	"encoding/json"
	"io"
	"os"
	"strings"
	"testing"
)

// The offline TV title audit feeds listing metadata through the catalog's read
// projection. An optional workTitle must come from an accepted English work fact.
func TestOfflineTitleAuditProjection(t *testing.T) {
	path := os.Getenv("OPENIPTV_TITLE_AUDIT_INPUT")
	if path == "" {
		t.Skip("run deploy/tizen/bench/title-audit.cjs to audit a listing")
	}
	in, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer in.Close()
	out, err := os.OpenFile(os.Getenv("OPENIPTV_TITLE_AUDIT_OUTPUT"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		t.Fatal(err)
	}
	defer out.Close()
	w := bufio.NewWriter(out)
	enc, dec := json.NewEncoder(w), json.NewDecoder(in)
	for n := 1; ; n++ {
		var row struct {
			ID              string            `json:"id"`
			Kind            string            `json:"kind"`
			Name            string            `json:"name"`
			TMDB            json.RawMessage   `json:"tmdb,omitempty"`
			Category        string            `json:"category,omitempty"`
			DetailName      string            `json:"detailName,omitempty"`
			WorkTitle       string            `json:"workTitle,omitempty"`
			EnglishEdition  string            `json:"englishEdition,omitempty"`
			ExpectedCatalog string            `json:"expectedCatalog,omitempty"`
			Expected        string            `json:"expected,omitempty"`
			Presentation    MediaPresentation `json:"presentation"`
		}
		if err := dec.Decode(&row); err == io.EOF {
			break
		} else if err != nil || row.ID == "" || (row.Kind != "movie" && row.Kind != "series") {
			t.Fatalf("invalid title audit input at row %d", n)
		}
		m := Media{Type: strings.ToUpper(row.Kind), Name: row.Name}
		populateMediaDerived(&m)
		if row.WorkTitle != "" || row.EnglishEdition != "" {
			fact, _ := json.Marshal(row.WorkTitle)
			m.Presentation.DisplayTitle = resolvedDisplayTitle(string(fact), row.EnglishEdition, m.Presentation.DisplayTitle)
		}
		row.Presentation = m.Presentation
		if err := enc.Encode(row); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Flush(); err != nil {
		t.Fatal(err)
	}
}
