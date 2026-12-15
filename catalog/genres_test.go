package main

import (
	"slices"
	"strings"
	"testing"
)

func TestMapGenreTextReadsTMDBAndProviderGenres(t *testing.T) {
	tests := []struct {
		text string
		want []string
	}{
		// TMDB movie and TV lists.
		{"Action & Adventure", []string{"action", "adventure"}},
		{"Sci-Fi & Fantasy", []string{"science_fiction", "fantasy"}},
		{"War & Politics", []string{"war"}},
		{"Soap|Kids|News|Reality|Talk", []string{"drama", "kids", "reality", "talk"}},
		{"TV Movie", nil},
		{"Science Fiction|Mystery|Western|Music|History|Documentary|Family|Romance|Horror|Thriller|Crime|Comedy|Animation",
			[]string{"science_fiction", "mystery", "western", "music", "history", "documentary", "family", "romance",
				"horror", "thriller", "crime", "comedy", "animation"}},
		// Provider text.
		{" Drama, crime | DRAMA ;Thriller/ ", []string{"drama", "crime", "thriller"}},
		{"Comedy Drama", []string{"comedy", "drama"}},
		{"دراما ,جريمة", []string{"drama", "crime"}},
		{"أكشن، إثارة", []string{"action", "thriller"}},
		{"اكشن / كوميديا / خيال علمي", []string{"action", "comedy", "science_fiction"}},
		{"رعب - تشويق", []string{"horror", "thriller"}},
		{"رسوم متحركة, عائلي, مغامرة", []string{"animation", "family", "adventure"}},
		{"وثائقي، تاريخي، حربي", []string{"documentary", "history", "war"}},
		{"رومانسي, غموض, فانتازيا, موسيقي", []string{"romance", "mystery", "fantasy", "music"}},
		{"أطفال، رياضة", []string{"kids", "sport"}},
		{"أنمي", []string{"anime"}},
		{"Comédie, Drame, Policier, Épouvante-horreur", []string{"comedy", "drama", "crime", "horror"}},
		{"Science-Fiction, Aventure, Téléfilm", []string{"science_fiction", "adventure"}},
		{"Aksiyon, Bilim Kurgu, Suç, Gerilim, Savaş", []string{"action", "science_fiction", "crime", "thriller", "war"}},
		{"Δράμα / Αστυνομική", []string{"drama", "crime"}},
		{"", nil},
		{"Bollywood", nil},
	}
	for _, test := range tests {
		if got := mapGenreText(test.text); !slices.Equal(got, test.want) {
			t.Errorf("mapGenreText(%q) = %q, want %q", test.text, got, test.want)
		}
	}
}

func TestResolveWorkGenresPrefersTMDBThenProviderThenModel(t *testing.T) {
	tests := []struct {
		name   string
		facts  mediaGenreFacts
		copies []mediaGenreCopy
		want   []string
	}{
		{name: "TMDB first, three at most",
			facts:  mediaGenreFacts{TMDBGenres: []string{"Action & Adventure", "Comedy", "Crime"}, AIGenres: []string{"Drama"}},
			copies: []mediaGenreCopy{{Genre: "Drama"}},
			want:   []string{"action", "adventure", "comedy"}},
		{name: "provider genre without TMDB",
			facts:  mediaGenreFacts{AIGenres: []string{"Horror"}},
			copies: []mediaGenreCopy{{Genre: "Bollywood"}, {Genre: "دراما ,جريمة"}},
			want:   []string{"drama", "crime"}},
		{name: "category name when no copy's genre maps",
			copies: []mediaGenreCopy{{Category: "EN| HORROR MOVIES"}},
			want:   []string{"horror"}},
		{name: "the model last",
			facts:  mediaGenreFacts{AIGenres: []string{"Science Fiction", "Thriller"}},
			copies: []mediaGenreCopy{{Genre: "Bollywood", Category: "EN| NEW RELEASES"}},
			want:   []string{"science_fiction", "thriller"}},
		{name: "Japanese animation is anime",
			facts: mediaGenreFacts{TMDBGenres: []string{"Animation", "Action & Adventure", "Sci-Fi & Fantasy"}, Language: "ja"},
			want:  []string{"anime", "animation", "action"}},
		{name: "animation from elsewhere is not",
			facts: mediaGenreFacts{TMDBGenres: []string{"Animation", "Family"}, Language: "en", Country: "US"},
			want:  []string{"animation", "family"}},
		{name: "a JP origin country makes anime too",
			facts: mediaGenreFacts{TMDBGenres: []string{"Animation"}, Country: "JP"},
			want:  []string{"anime", "animation"}},
		{name: "the provider's ANM section",
			copies: []mediaGenreCopy{{Name: "AR-ANM-S - One Piece", Genre: "Action, Adventure"}},
			want:   []string{"anime", "action", "adventure"}},
		{name: "an anime category",
			facts:  mediaGenreFacts{TMDBGenres: []string{"Drama"}},
			copies: []mediaGenreCopy{{Category: "AR| ANIME"}},
			want:   []string{"anime", "drama"}},
		{name: "unknown", copies: []mediaGenreCopy{{Genre: "Bollywood", Category: "EN| NEW"}}, want: []string{}},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := resolveWorkGenres(test.facts, test.copies); !slices.Equal(got, test.want) {
				t.Fatalf("genres = %q, want %q", got, test.want)
			}
		})
	}
}

func TestMediaGenreVocabularyMatchesTheContract(t *testing.T) {
	ids := make([]string, 0, len(mediaGenres))
	for _, genre := range mediaGenres {
		ids = append(ids, genre.ID)
	}
	want := "action adventure animation anime comedy crime documentary drama family fantasy history horror kids music " +
		"mystery reality romance science_fiction sport talk thriller war western"
	if strings.Join(ids, " ") != want {
		t.Fatalf("vocabulary = %s", strings.Join(ids, " "))
	}
	if mediaGenreName("science_fiction") != "Sci-Fi" || mediaGenreDisplay([]string{"drama", "crime"}) != "Drama / Crime" {
		t.Fatal("display names changed")
	}
	// The model's facts store English names; each maps back to its id.
	for _, genre := range mediaGenres {
		if got := mapGenreText(genreFactName(genre.ID)); !slices.Equal(got, []string{genre.ID}) {
			t.Errorf("fact name %q maps to %q", genreFactName(genre.ID), got)
		}
	}
}

func TestFillMediaGenreDisplayKeepsAReadableProviderGenre(t *testing.T) {
	tests := []struct {
		name, title, genre string
		genres             []string
		want               string
	}{
		{name: "empty provider genre", title: "The Bear", genres: []string{"comedy", "drama"}, want: "Comedy / Drama"},
		{name: "Greek genre on a Latin title", title: "The Bear", genre: "Δράμα", genres: []string{"drama"}, want: "Drama"},
		{name: "readable provider genre stays", title: "The Bear", genre: "Comedy", genres: []string{"drama"}, want: "Comedy"},
		{name: "Arabic genre on an Arabic title stays", title: "باب الحارة", genre: "دراما", genres: []string{"drama"}, want: "دراما"},
		{name: "nothing resolved", title: "The Bear", genre: "", want: ""},
	}
	for _, test := range tests {
		media := Media{Name: test.title, Genre: test.genre, Genres: test.genres}
		media.Presentation.DisplayTitle = test.title
		fillMediaGenreDisplay(&media)
		if media.Genre != test.want {
			t.Errorf("%s: genre = %q, want %q", test.name, media.Genre, test.want)
		}
	}
}
