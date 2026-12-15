package webapp

import "testing"

func TestTitleMonogram(t *testing.T) {
	for _, test := range []struct {
		title string
		want  string
	}{
		{title: "The Last Horizon", want: "LH"},
		{title: "After the Rain", want: "AR"},
		{title: "Atlas", want: "AT"},
		{title: "The", want: "TH"},
		{title: "Étoile", want: "ÉT"},
		{title: "東京テレビ", want: "東京"},
	} {
		t.Run(test.title, func(t *testing.T) {
			if got := titleMonogram(test.title); got != test.want {
				t.Fatalf("titleMonogram(%q) = %q, want %q", test.title, got, test.want)
			}
		})
	}
}
