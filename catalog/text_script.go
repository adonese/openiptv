package main

import "unicode"

// textScript is a coarse writing-system class. It only separates scripts that
// a card can show side by side by mistake; it is not a language detector.
type textScript uint8

const (
	scriptNone textScript = iota
	scriptLatin
	scriptArabic
	scriptHebrew
	scriptCyrillic
	scriptGreek
	scriptCJK
	scriptOther
)

func letterScript(r rune) textScript {
	if !unicode.IsLetter(r) {
		return scriptNone
	}
	switch {
	case unicode.Is(unicode.Latin, r):
		return scriptLatin
	case unicode.Is(unicode.Arabic, r):
		return scriptArabic
	case unicode.Is(unicode.Hebrew, r):
		return scriptHebrew
	case unicode.Is(unicode.Cyrillic, r):
		return scriptCyrillic
	case unicode.Is(unicode.Greek, r):
		return scriptGreek
	case unicode.In(r, unicode.Han, unicode.Hiragana, unicode.Katakana, unicode.Hangul):
		return scriptCJK
	default:
		return scriptOther
	}
}

// dominantScript returns the script with the most letters. Text without
// letters (digits, punctuation, episode codes such as "2") has none.
func dominantScript(value string) textScript {
	var counts [scriptOther + 1]int
	for _, r := range value {
		counts[letterScript(r)]++
	}
	best, bestCount := scriptNone, 0
	for script := scriptLatin; script <= scriptOther; script++ {
		if counts[script] > bestCount {
			best, bestCount = script, counts[script]
		}
	}
	return best
}

// latinTitled reports whether most letters of a title are Latin.
func latinTitled(value string) bool {
	latin, other := 0, 0
	for _, r := range value {
		switch letterScript(r) {
		case scriptNone:
		case scriptLatin:
			latin++
		default:
			other++
		}
	}
	return latin > 0 && latin >= other
}

// predominantlyNonLatin reports whether most letters are outside the Latin
// script (Arabic, Greek, Cyrillic, Hebrew, CJK, ...).
func predominantlyNonLatin(value string) bool {
	latin, other := 0, 0
	for _, r := range value {
		switch letterScript(r) {
		case scriptNone:
		case scriptLatin:
			latin++
		default:
			other++
		}
	}
	return other > latin
}
