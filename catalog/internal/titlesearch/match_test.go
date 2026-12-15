package titlesearch

import "testing"

func TestCompletions(t *testing.T) {
	for _, tc := range []struct {
		query, title string
	}{
		{"spid", "Spider-Man"}, {"spiderma", "Spider-Man"},
		{"spidr ma", "Spider-Man"}, {"man spid", "Spider-Man"},
		{"harry poter", "Harry Potter and the Prisoner of Azkaban"},
		{"harry ptoter", "Harry Potter"}, {"hary pot", "Harry Potter"},
		{"braking ba", "Breaking Bad"}, {"brreak", "Breaking Bad"},
		{"angel's", "Angel’s Egg"}, {"amelie", "Amélie"},
		{"العرب", "الـعَرَبيّة"}, {"東京", "東京物語"},
		{"bbc2", "BBC 2"}, {"wall e", "WALL·E"},
	} {
		if New(tc.query).Score(tc.title) <= 0 {
			t.Errorf("missing %q for %q", tc.title, tc.query)
		}
	}
	for _, tc := range []struct{ query, title string }{
		{"the", "Other"}, {"!", "Moon"}, {"be", "Maybe"},
		{"harry", "Hair"}, {"bbc 1", "BBC 2"}, {"1917", "1918"},
		{"moon moon", "Moon Rising"}, {"potter", "Planet Earth"},
		{"b z", "Breaking Bad"}, {"dune", "Dancing in the Dark"},
	} {
		if New(tc.query).Score(tc.title) > 0 {
			t.Errorf("unrelated %q for %q", tc.title, tc.query)
		}
	}
}

func TestCompletesRequiresAnExtensionWithoutSpellingChanges(t *testing.T) {
	for _, tc := range []struct {
		text, title string
		want        bool
	}{
		{"harry po", "Harry Potter", true},
		{"spiderm", "Spider-Man", true},
		{"عرب", "القناة العربية", false},
		{"العر", "القناة العربية", true},
		{"dune", "Dune", false},
		{"wall e", "WALL·E", false},
		{"braking", "Breaking Bad", false},
		{"", "Alien", false},
	} {
		if New(tc.text).Completes(tc.title) != tc.want {
			t.Errorf("input %q, title %q, want completion %t", tc.text, tc.title, tc.want)
		}
	}
}

func TestCompletionOrder(t *testing.T) {
	q := New("moon")
	prev := 1001
	for _, title := range []string{"Moon", "Moonlight", "Moonrise Kingdom", "The Moon", "Honeymoon", "Moomin", "Earth"} {
		if score := q.Score(title); score >= prev {
			t.Errorf("%s scored %d after %d", title, score, prev)
		} else {
			prev = score
		}
	}
}

func BenchmarkPage(b *testing.B) {
	query := New("harry poter")
	titles := []string{"Harry Potter and the Goblet of Fire", "The Talented Mr. Ripley", "بحر الظلام", "Pottersville"}
	for b.Loop() {
		for range 24 {
			for _, title := range titles {
				query.Score(title)
			}
		}
	}
}
