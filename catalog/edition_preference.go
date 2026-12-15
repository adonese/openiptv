package main

import (
	"strings"

	"golang.org/x/text/language"
)

// Measured on 2026-11-06 through the home network: 12 frames and the full
// track list from each of 31 provider copies across 17 sections.
//
// Burned-in subtitles were seen in every sampled copy from these sections
// whose frames contained dialogue: GR 1/1 (Greek), AL 2/2 (Albanian),
// TR 1/1 (Turkish). IS was mixed (1 of 2) and AR-SUBS is already covered by
// its explicit SUBS marker. No subtitle text was seen in the NF, SC, 4K-SC,
// NL, EN, UNV, PT, DE, 4K-DE, ES, FR or RU copies. The value is the burned-in
// language. The samples are small, so the presentation hint stays "likely".
var providerBurnedInMarketLanguages = map[string]string{
	"GR": "el",
	"AL": "sq",
	"TR": "tr",
}

const providerMarketProvenance = "provider_market_sample"

// editionPrefixTokens returns the normalized tokens of a provider title's
// leading section label ("4K-GR - Title" -> [4K GR]), or nil without one.
func editionPrefixTokens(name string) []string {
	separator, _ := providerTitleSeparator(name)
	if separator <= 0 || separator > 16 {
		return nil
	}
	parts := providerPrefixParts(name[:separator])
	if len(parts) == 0 || len(parts) > 4 {
		return nil
	}
	tokens := make([]string, 0, len(parts))
	for _, part := range parts {
		tokens = append(tokens, normalizeProviderToken(part))
	}
	return tokens
}

// editionMarketBurnedInLanguages reports the burned-in subtitle language a
// provider market section implies, independently of explicit SUB markers.
func editionMarketBurnedInLanguages(name string) []string {
	for _, token := range editionPrefixTokens(name) {
		if language := providerBurnedInMarketLanguages[token]; language != "" {
			return []string{language}
		}
	}
	return nil
}

// editionLikelyBurnedIn combines explicit subtitle markers (AR-SUBS, HARDSUB)
// with the sampled market sections above.
func editionLikelyBurnedIn(name string) bool {
	if hint := parseProviderIdentityTitle(name).SubtitleHint; hint != nil && hint.BurnedIn == presentationBurnedInLikely {
		return true
	}
	return len(editionMarketBurnedInLanguages(name)) > 0
}

// mediaVideoWidth is the best measured picture width of a copy, 0 if unknown.
// Width, not height, sets the quality class: wide films measured 3840x1600
// (4K) and 1920x800 (1080p).
func mediaVideoWidth(media Media) int {
	if media.VideoMetadata != nil && media.VideoMetadata.Width > 0 {
		return media.VideoMetadata.Width
	}
	if media.TechnicalInfo != nil && media.TechnicalInfo.Width > 0 {
		return media.TechnicalInfo.Width
	}
	return 0
}

// mediaHasSelectableSubtitles reports whether a playback client measured at
// least one selectable subtitle track in the copy's container.
//
// In the 2026-11-06 sample, selectable subtitle tracks were present on NF
// (36-43), NL (43), 4K-SC (4-5), ES (3), 4K-DE (1-6), EN (1) and IS (1)
// copies, and absent on AR-SUBS, DE, FR, RU, TR, GR and PT copies. Every copy
// with selectable tracks showed no burned-in text, so a non-empty list is a
// positive sign of a clean picture. An empty or unknown list is not evidence
// either way: the clean PT copy and the burned-in GR copy both had none.
func mediaHasSelectableSubtitles(media Media) bool {
	return media.VideoMetadata != nil && len(media.VideoMetadata.SubtitleTracks) > 0
}

// editionPreferenceScore orders copies of one title as the owner asked: no
// burned-in subtitles first, then the largest picture (4K, then 1080p), and
// within one picture class a copy with measured selectable subtitles first.
// videoWidth is the measured width, 0 when unknown; then a 4K label in the
// name stands in (all four sampled "4K-" copies measured 3840 wide).
// selectableSubtitles is mediaHasSelectableSubtitles. Its +40 stays below
// every gap between picture classes (the 720p class is +50 so that an SD copy
// with subtitles still ranks below it), and below the burned-in penalty.
//
// Only the movie branch of GET /v1/media/{id}/versions reads this score;
// recommendations, Continue watching and series keep their own order.
func editionPreferenceScore(name string, videoWidth int, selectableSubtitles bool) int {
	score := 0
	if editionLikelyBurnedIn(name) {
		score -= 600
	}
	if videoWidth <= 0 {
		for _, token := range editionPrefixTokens(name) {
			switch providerQualityTags[token] {
			case "8K", "4K", "UHD", "2160P":
				videoWidth = 3840
			}
		}
	}
	switch {
	case videoWidth >= 3800:
		score += 200
	case videoWidth >= 1900:
		score += 100
	case videoWidth >= 1270:
		score += 50
	}
	if selectableSubtitles {
		score += 40
	}
	return score
}

// knownTrackLanguage returns the declared primary language, without guessing
// one from a region, a market label or an undetermined tag.
func knownTrackLanguage(raw string) string {
	raw = normalizeSubtitleLanguage(raw)
	if raw == "" || len(raw) > maximumTrackLanguageLength {
		return ""
	}
	tag, err := language.Parse(raw)
	if err != nil {
		return ""
	}
	base, _, _ := tag.Raw()
	switch code := strings.ToLower(base.String()); code {
	case "und", "zxx", "mis", "mul":
		return ""
	default:
		return code
	}
}

// With a requested language, rank a known match above an unknown copy,
// then a copy measured to have only other languages (or no audio).
func movieAudioPreference(media Media, wanted string) int {
	if wanted == "" || media.VideoMetadata == nil || media.VideoMetadata.AudioTracks == nil {
		return 0
	}
	score := -1
	for _, track := range media.VideoMetadata.AudioTracks {
		switch knownTrackLanguage(track.Language) {
		case wanted:
			return 1
		case "":
			score = 0
		}
	}
	return score
}
