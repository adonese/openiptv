package webapp

import "testing"

func TestTechnicalPresentationOmitsUnknownMeasurements(t *testing.T) {
	for _, test := range []struct {
		name string
		info *TechnicalInfo
		want string
	}{
		{"absent", nil, ""},
		{"empty", &TechnicalInfo{}, ""},
		{"dimensions only", &TechnicalInfo{Width: 3840, Height: 2160}, "3840×2160"},
		{"frame rate only", &TechnicalInfo{FrameRateFPS: 25}, "25.00 fps"},
		{"complete", &TechnicalInfo{Width: 1920, Height: 1080, FrameRateFPS: 50}, "1920×1080 · 50.00 fps"},
	} {
		t.Run(test.name, func(t *testing.T) {
			got := mediaView(Media{TechnicalInfo: test.info}, "").Technical
			if got != test.want {
				t.Fatalf("technical label = %q, want %q", got, test.want)
			}
		})
	}
}
