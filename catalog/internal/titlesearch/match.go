// Package titlesearch ranks a bounded set of autocomplete candidates. Retrieval
// belongs to the catalog index. These helpers never load a catalog or match plot
// and cast text, and the web UI can reuse them on the page it already fetched.
package titlesearch

import (
	"strings"
	"unicode"
	"unicode/utf8"

	"golang.org/x/text/unicode/norm"
)

// Normalize folds spacing and decoration in the same way as the TV keypad.
// This is a search key only. It must never be used to infer content identity.
func Normalize(value string) string {
	var b strings.Builder
	b.Grow(len(value))
	space := false
	for _, r := range norm.NFKD.String(value) {
		switch {
		case unicode.IsMark(r), r == '\u0640', r == '\'', r == '’':
			continue
		case unicode.IsLetter(r), unicode.IsDigit(r):
			if space {
				b.WriteByte(' ')
				space = false
			}
			b.WriteRune(unicode.ToLower(r))
		default:
			space = b.Len() > 0
		}
	}
	return b.String()
}

type Query struct {
	text, compact string
	words         []string
	length        int
}

func New(text string) Query {
	text = Normalize(text)
	compact := strings.ReplaceAll(text, " ", "")
	return Query{text, compact, strings.Fields(text), utf8.RuneCountInString(compact)}
}

// Completes identifies suggestions that extend the input without changing
// its spelling. The input itself is already visible in the search box.
func (q Query) Completes(title string) bool {
	name := Normalize(title)
	compact := strings.ReplaceAll(name, " ", "")
	return q.length > 0 && compact != q.compact &&
		(strings.HasPrefix(compact, q.compact) || strings.Contains(name, " "+q.text))
}

// Score returns zero for an unrelated title. Exact names precede title and
// word completions, then compact fragments, then spelling corrections. Within
// a tier prefer less typing to finish. Preserve the catalog order on ties.
func (q Query) Score(title string) int {
	if q.text == "" {
		return 0
	}
	name := Normalize(title)
	if name == "" {
		return 0
	}
	compact := strings.ReplaceAll(name, " ", "")
	bonus := 100 - min(100, max(0, utf8.RuneCountInString(compact)-q.length))
	switch {
	case name == q.text:
		return 1000
	case compact == q.compact:
		return 975
	case strings.HasPrefix(name, q.text), strings.HasPrefix(compact, q.compact):
		return 800 + bonus
	case strings.Contains(name, " "+q.text):
		return 650 + bonus
	}
	// Two or more words may be in a different order or partially typed.
	// Do not count the same word twice, or turn a channel/season number
	// into a spelling correction.
	if len(q.words) <= 12 {
		words := strings.Fields(name)
		matched, corrected := 0, false
		for _, term := range q.words {
			best := -1
			for i, word := range words {
				if strings.HasPrefix(word, term) && (best < 0 || len(word) < len(words[best])) {
					best = i
				}
			}
			if best < 0 && !corrected && canCorrect(term) {
				for i, word := range words {
					if word != "" && nearPrefix([]rune(term), []rune(word)) {
						best, corrected = i, true
						break
					}
				}
			}
			if best < 0 {
				break
			}
			words[best] = ""
			matched++
		}
		if matched == len(q.words) {
			if !corrected {
				return 500 + bonus
			}
			return 150 + bonus
		}
	}
	if q.length >= 4 && strings.Contains(compact, q.compact) {
		return 350 + bonus
	}
	if q.length >= 5 && canCorrect(q.compact) && nearPrefix([]rune(q.compact), []rune(compact)) {
		return 100 + bonus
	}
	return 0
}

func canCorrect(word string) bool {
	return utf8.RuneCountInString(word) >= 4 && !strings.ContainsFunc(word, unicode.IsDigit)
}

// nearPrefix accepts one missing, extra, substituted or transposed rune.
// Comparing only the suffix after the first difference is linear in the
// query length, including for a partially typed final word.
func nearPrefix(term, word []rune) bool {
	if len(word)+1 < len(term) {
		return false
	}
	for len(term) != 0 && len(word) != 0 && term[0] == word[0] {
		term, word = term[1:], word[1:]
	}
	if len(term) == 0 || prefix(term[1:], word) {
		return true
	}
	if len(word) == 0 {
		return false
	}
	return prefix(term[1:], word[1:]) || prefix(term, word[1:]) ||
		len(term) >= 2 && len(word) >= 2 && term[0] == word[1] && term[1] == word[0] && prefix(term[2:], word[2:])
}

func prefix(term, word []rune) bool {
	if len(term) > len(word) {
		return false
	}
	for i, r := range term {
		if word[i] != r {
			return false
		}
	}
	return true
}
