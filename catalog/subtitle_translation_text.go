package main

import (
	"html"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

var (
	assOverride     = regexp.MustCompile(`\{\\[^}\n]*\}`)
	subtitleBreak   = regexp.MustCompile(`(?i)<br\s*/?>`)
	subtitleTag     = regexp.MustCompile(`</?[a-zA-Z][a-zA-Z0-9]*(?:[.\s][^<>]*)?\s*/?>`)
	subtitleEscapes = strings.NewReplacer(`\N`, "\n", `\n`, "\n", `\h`, " ", "\r\n", "\n", "\r", "\n")
)

// Strip presentation commands without stripping the joiner and non-joiner
// used in Persian and other scripts, or changing numerals and punctuation.
func plainSubtitleText(text string) string {
	return stripSubtitleFormatting(html.UnescapeString(text))
}

func stripSubtitleFormatting(text string) string {
	text = subtitleBreak.ReplaceAllString(text, "\n")
	text = subtitleTag.ReplaceAllString(text, "")
	text = assOverride.ReplaceAllString(text, "")
	text = subtitleEscapes.Replace(text)
	text = strings.Map(func(r rune) rune {
		if unicode.Is(unicode.Bidi_Control, r) || r == '\ufeff' || (unicode.IsControl(r) && r != '\n' && r != '\t') {
			return -1
		}
		return r
	}, text)
	var lines []string
	for line := range strings.SplitSeq(text, "\n") {
		if line = strings.Join(strings.Fields(line), " "); line != "" {
			lines = append(lines, line)
		}
	}
	return strings.Join(lines, "\n")
}

// Keep intentional one- and two-line captions. For crowded cues, choose the
// whitespace nearest the middle without splitting a word or changing timing.
func translatedSubtitleText(text string) string {
	return wrapSubtitleText(plainSubtitleText(text))
}

func wrapSubtitleText(text string) string {
	lines := strings.Split(text, "\n")
	const lineWidth = 42
	if len(lines) == 2 || utf8.RuneCountInString(text) <= lineWidth && len(lines) == 1 {
		return text
	}
	line := strings.Join(lines, " ")
	total := utf8.RuneCountInString(line)
	best, distance, runes := -1, total, 0
	for index, r := range line {
		if r == ' ' {
			diff := max(total-2*runes, 2*runes-total)
			if diff < distance {
				best, distance = index, diff
			}
		}
		runes++
	}
	if best < 0 {
		return line
	}
	return line[:best] + "\n" + line[best+1:]
}

// Saved translations predate plain-text output. Clean their presentation at
// read time so an existing selection retains its ID and needs no new job.
// Text already decoded at write time must not be entity-decoded again.
func displaySavedSubtitleText(text string) string {
	return wrapSubtitleText(stripSubtitleFormatting(text))
}

func displaySavedSubRip(content string) string {
	blocks := strings.Split(content, "\n\n")
	for i, block := range blocks {
		lines := strings.SplitN(block, "\n", 3)
		if len(lines) == 3 && subRipIndexPattern.MatchString(lines[0]) {
			blocks[i] = lines[0] + "\n" + lines[1] + "\n" + displaySavedSubtitleText(lines[2])
		}
	}
	return strings.Join(blocks, "\n\n")
}
