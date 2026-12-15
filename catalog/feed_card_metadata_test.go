package main

import "testing"

func TestFeedCardPlotStaysInTheTitleLanguage(t *testing.T) {
	tests := []struct {
		name, overview, plot, title, want string
	}{
		{name: "English overview replaces a provider plot", overview: "A detective returns.", plot: "Ένας ντετέκτιβ.", title: "The Bear", want: "A detective returns."},
		{name: "Arabic title keeps its provider plot", overview: "A family drama.", plot: "دراما عائلية", title: "باب الحارة", want: "دراما عائلية"},
		{name: "Latin title drops an Arabic plot", plot: "دراما عائلية في دمشق", title: "Leverage: Redemption", want: ""},
		{name: "Latin title drops a Cyrillic plot", plot: "Детектив возвращается домой.", title: "Dark", want: ""},
		{name: "Latin title keeps a Latin plot", plot: "Un détective revient.", title: "Lupin", want: "Un détective revient."},
		{name: "Cyrillic title keeps its plot", plot: "Детектив возвращается домой.", title: "Тьма", want: "Детектив возвращается домой."},
		{name: "Cyrillic title prefers the overview", overview: "A detective returns.", plot: "Детектив.", title: "Тьма", want: "A detective returns."},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := feedCardPlot(test.overview, test.plot, test.title); got != test.want {
				t.Fatalf("plot = %q, want %q", got, test.want)
			}
		})
	}
}

func TestFeedCardGenrePrefersResolvedThenEnglishTMDBGenres(t *testing.T) {
	tests := []struct {
		name     string
		resolved []string
		tmdb     []string
		genre    string
		title    string
		want     string
	}{
		{name: "resolved genres come first", resolved: []string{"anime", "action"}, tmdb: []string{"Animation"}, genre: "انمي", title: "Naruto", want: "Anime / Action"},
		{name: "resolved genres apply to Arabic titles", resolved: []string{"drama", "crime"}, genre: "دراما ,جريمة", title: "باب الحارة", want: "Drama / Crime"},
		{name: "three TMDB genres title cased", tmdb: []string{"Action & Adventure", "sci-fi & fantasy", "Drama", "Comedy"}, genre: "Δράμα", title: "Dark", want: "Action & Adventure / Sci-Fi & Fantasy / Drama"},
		{name: "TMDB genres apply to Arabic titles", tmdb: []string{"Drama"}, genre: "دراما", title: "باب الحارة", want: "Drama"},
		{name: "provider separators and duplicates", genre: " Drama, crime | DRAMA ;Thriller/ ", title: "Lost", want: "Drama / crime / Thriller"},
		{name: "Latin title drops a Greek genre", genre: "Δράμα / Αστυνομική", title: "The Bear", want: ""},
		{name: "Arabic title keeps an Arabic genre", genre: "دراما ,جريمة", title: "باب الحارة", want: "دراما / جريمة"},
		{name: "empty", title: "Lost", want: ""},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := feedCardGenre(test.resolved, test.tmdb, test.genre, test.title); got != test.want {
				t.Fatalf("genre = %q, want %q", got, test.want)
			}
		})
	}
}
