package main

import (
	"archive/zip"
	"bytes"
	"compress/gzip"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf16"
	"unicode/utf8"

	"golang.org/x/text/encoding/charmap"
)

// OpenSubtitles files arrive as SubRip in many shapes: zipped or gzipped,
// UTF-8 or UTF-16 with a byte-order mark, or in a legacy 8-bit charset.
// decodeSubtitlePayload turns them into cues the way the Android app's
// SubtitlePayloadDecoder reads them, so the TV only ever sees UTF-8 SubRip.

const (
	maximumSubtitleDownloadBytes   = 8 << 20
	maximumSubtitleExpandedBytes   = 4 << 20
	maximumSubtitleArchiveEntries  = 64
	maximumServedSubtitleFileBytes = 2 << 20
)

var (
	errSubtitleFileTooLarge    = errors.New("the subtitle file is too large")
	errSubtitleFileUnsupported = errors.New("the subtitle file is not a readable SubRip or WebVTT file")
)

type subtitleTextFormat int

const (
	subtitleFormatUnknown subtitleTextFormat = iota
	subtitleFormatSubRip
	subtitleFormatWebVTT
)

var (
	subtitleSubRipTimingHint = regexp.MustCompile(`(?m)\d{2}:\d{2}:\d{2},\d{3}\s*-->`)
	subtitleWebVTTTimingHint = regexp.MustCompile(`(?m)(?:\d{2}:)?\d{2}:\d{2}\.\d{3}\s*-->`)
	webVTTTimingPattern      = regexp.MustCompile(
		`^\s*((?:\d{1,3}:)?\d{1,2}:\d{1,2}[.,]\d{1,3})\s*-->\s*((?:\d{1,3}:)?\d{1,2}:\d{1,2}[.,]\d{1,3})`)
	// Voice, class, language and ruby spans and inline timestamps have no
	// SubRip meaning; <i>, <b> and <u> are kept.
	webVTTTagPattern  = regexp.MustCompile(`</?(?:c|v|lang|ruby|rt)(?:[.\s][^>]*)?>|<\d[\d:.]*>`)
	webVTTEntities    = strings.NewReplacer("&amp;", "&", "&lt;", "<", "&gt;", ">", "&nbsp;", "\u00a0", "&lrm;", "\u200e", "&rlm;", "\u200f")
	subtitleZipPrefix = []byte("PK\x03\x04")
	subtitleUTF8BOM   = []byte{0xef, 0xbb, 0xbf}
)

// decodeSubtitlePayload returns the cues of a downloaded file. language, the
// one the viewer asked for, chooses the legacy charset of a non-UTF file.
func decodeSubtitlePayload(payload []byte, fileName, language string) ([]subtitleCue, error) {
	if len(payload) > maximumSubtitleDownloadBytes {
		return nil, errSubtitleFileTooLarge
	}
	name := subtitleBaseName(fileName)
	switch {
	case bytes.HasPrefix(payload, subtitleZipPrefix):
		return decodeSubtitleZip(payload, language)
	case bytes.HasPrefix(payload, []byte{0x1f, 0x8b}):
		reader, err := gzip.NewReader(bytes.NewReader(payload))
		if err != nil {
			return nil, errSubtitleFileUnsupported
		}
		defer reader.Close()
		expanded, err := readSubtitleBounded(reader, maximumSubtitleExpandedBytes)
		if err != nil {
			return nil, err
		}
		return decodeSubtitleText(expanded, strings.TrimSuffix(name, ".gz"), language)
	default:
		return decodeSubtitleText(payload, name, language)
	}
}

// decodeSubtitleZip reads the first SubRip entry, else the first WebVTT one.
// An archive with an unsafe entry name is refused as a whole.
func decodeSubtitleZip(payload []byte, language string) ([]subtitleCue, error) {
	archive, err := zip.NewReader(bytes.NewReader(payload), int64(len(payload)))
	if err != nil || len(archive.File) > maximumSubtitleArchiveEntries {
		return nil, errSubtitleFileUnsupported
	}
	for _, file := range archive.File {
		if !safeSubtitleArchiveName(file.Name) {
			return nil, errSubtitleFileUnsupported
		}
	}
	// Entries share one expansion budget, so a zip bomb cannot grow past it.
	budget := maximumSubtitleExpandedBytes
	open := func(file *zip.File) ([]subtitleCue, error) {
		entry, err := file.Open()
		if err != nil {
			return nil, errSubtitleFileUnsupported
		}
		defer entry.Close()
		data, err := readSubtitleBounded(entry, budget)
		if err != nil {
			return nil, err
		}
		budget -= len(data)
		return decodeSubtitleText(data, file.Name, language)
	}
	var webVTT *zip.File
	for _, file := range archive.File {
		if file.FileInfo().IsDir() {
			continue
		}
		switch subtitleFormatFromName(file.Name) {
		case subtitleFormatSubRip:
			return open(file)
		case subtitleFormatWebVTT:
			if webVTT == nil {
				webVTT = file
			}
		}
	}
	if webVTT == nil {
		return nil, errSubtitleFileUnsupported
	}
	return open(webVTT)
}

func decodeSubtitleText(data []byte, fileName, language string) ([]subtitleCue, error) {
	if len(data) > maximumSubtitleExpandedBytes {
		return nil, errSubtitleFileTooLarge
	}
	text, err := decodeSubtitleCharset(data, language)
	if err != nil {
		return nil, errSubtitleFileUnsupported
	}
	text = strings.TrimPrefix(text, "\ufeff")
	text = strings.ReplaceAll(text, "\r\n", "\n")
	text = strings.ReplaceAll(text, "\r", "\n")
	if strings.ContainsRune(text, 0) {
		return nil, errSubtitleFileUnsupported
	}
	if len(text) > maximumSubtitleExpandedBytes {
		return nil, errSubtitleFileTooLarge
	}
	format := subtitleFormatFromName(fileName)
	if strings.HasPrefix(strings.ToUpper(strings.TrimLeft(text, " \t\n")), "WEBVTT") {
		format = subtitleFormatWebVTT
	}
	if format == subtitleFormatUnknown {
		switch {
		case subtitleSubRipTimingHint.MatchString(text):
			format = subtitleFormatSubRip
		case subtitleWebVTTTimingHint.MatchString(text):
			format = subtitleFormatWebVTT
		default:
			return nil, errSubtitleFileUnsupported
		}
	}
	if format == subtitleFormatWebVTT {
		text = convertWebVTTToSubRip(text)
	}
	cues, err := parseSubRip(text)
	if err != nil {
		return nil, errSubtitleFileUnsupported
	}
	return cues, nil
}

// decodeSubtitleCharset honours a byte-order mark, then strict UTF-8. Other
// files are in the legacy Windows charset of the subtitle's script.
func decodeSubtitleCharset(data []byte, language string) (string, error) {
	switch {
	case bytes.HasPrefix(data, subtitleUTF8BOM):
		if rest := data[len(subtitleUTF8BOM):]; utf8.Valid(rest) {
			return string(rest), nil
		}
		return "", errSubtitleFileUnsupported
	case bytes.HasPrefix(data, []byte{0xfe, 0xff}):
		return decodeStrictUTF16(data[2:], binary.BigEndian)
	case bytes.HasPrefix(data, []byte{0xff, 0xfe}):
		return decodeStrictUTF16(data[2:], binary.LittleEndian)
	case utf8.Valid(data):
		return string(data), nil
	}
	legacy := charmap.Windows1252
	if subtitleLanguageUsesArabicScript(language) {
		legacy = charmap.Windows1256
	}
	decoded, err := legacy.NewDecoder().Bytes(data)
	return string(decoded), err
}

func subtitleLanguageUsesArabicScript(language string) bool {
	switch primarySubtitleTag(language) {
	case "ar", "fa", "ur", "fas", "per", "urd":
		return true
	}
	return false
}

func decodeStrictUTF16(data []byte, order binary.ByteOrder) (string, error) {
	if len(data)%2 != 0 {
		return "", errSubtitleFileUnsupported
	}
	var out strings.Builder
	out.Grow(len(data))
	for index := 0; index < len(data); index += 2 {
		unit := rune(order.Uint16(data[index:]))
		if !utf16.IsSurrogate(unit) {
			out.WriteRune(unit)
			continue
		}
		if index+3 >= len(data) {
			return "", errSubtitleFileUnsupported
		}
		decoded := utf16.DecodeRune(unit, rune(order.Uint16(data[index+2:])))
		if decoded == utf8.RuneError {
			return "", errSubtitleFileUnsupported
		}
		out.WriteRune(decoded)
		index += 2
	}
	return out.String(), nil
}

// convertWebVTTToSubRip rewrites WebVTT cues as SubRip. The header, NOTE,
// STYLE and REGION blocks and cue identifiers are dropped, timings gain hours
// and a comma, and cue settings and spans SubRip lacks are removed.
func convertWebVTTToSubRip(text string) string {
	var out strings.Builder
	index := 0
	for _, block := range subtitleTextBlocks(text) {
		first := strings.ToUpper(strings.TrimSpace(block[0]))
		if strings.HasPrefix(first, "WEBVTT") || strings.HasPrefix(first, "NOTE") || first == "STYLE" || first == "REGION" {
			continue
		}
		timing := -1
		for line, value := range block {
			if webVTTTimingPattern.MatchString(value) {
				timing = line
				break
			}
		}
		if timing < 0 {
			continue
		}
		match := webVTTTimingPattern.FindStringSubmatch(block[timing])
		start, startOK := parseWebVTTTime(match[1])
		end, endOK := parseWebVTTTime(match[2])
		if !startOK || !endOK {
			continue
		}
		lines := make([]string, 0, len(block)-timing-1)
		for _, line := range block[timing+1:] {
			if line = strings.TrimSpace(webVTTEntities.Replace(webVTTTagPattern.ReplaceAllString(line, ""))); line != "" {
				lines = append(lines, line)
			}
		}
		if len(lines) == 0 {
			continue
		}
		index++
		fmt.Fprintf(&out, "%d\n%s --> %s\n%s\n\n", index, formatSubRipTime(start), formatSubRipTime(end), strings.Join(lines, "\n"))
	}
	return out.String()
}

// subtitleTextBlocks splits text into runs of non-blank lines.
func subtitleTextBlocks(text string) [][]string {
	var blocks [][]string
	var current []string
	for _, line := range strings.Split(text, "\n") {
		if strings.TrimSpace(line) == "" {
			if len(current) > 0 {
				blocks = append(blocks, current)
				current = nil
			}
			continue
		}
		current = append(current, line)
	}
	if len(current) > 0 {
		blocks = append(blocks, current)
	}
	return blocks
}

func parseWebVTTTime(raw string) (int64, bool) {
	raw = strings.ReplaceAll(raw, ",", ".")
	clock, fraction, _ := strings.Cut(raw, ".")
	for len(fraction) < 3 {
		fraction += "0"
	}
	millis, err := strconv.ParseInt(fraction, 10, 64)
	if err != nil {
		return 0, false
	}
	parts := strings.Split(clock, ":")
	if len(parts) == 2 {
		parts = append([]string{"0"}, parts...)
	}
	values := make([]int64, 3)
	for index, part := range parts {
		value, err := strconv.ParseInt(part, 10, 64)
		if err != nil || value < 0 || (index > 0 && value > 59) {
			return 0, false
		}
		values[index] = value
	}
	return ((values[0]*60+values[1])*60+values[2])*1000 + millis, true
}

func subtitleFormatFromName(name string) subtitleTextFormat {
	name, _, _ = strings.Cut(name, "?")
	dot := strings.LastIndexByte(name, '.')
	if dot < 0 {
		return subtitleFormatUnknown
	}
	switch strings.ToLower(name[dot+1:]) {
	case "srt":
		return subtitleFormatSubRip
	case "vtt", "webvtt":
		return subtitleFormatWebVTT
	}
	return subtitleFormatUnknown
}

func subtitleBaseName(name string) string {
	name = name[strings.LastIndexAny(name, `/\`)+1:]
	if strings.TrimSpace(name) == "" {
		return "subtitle.srt"
	}
	return name
}

func safeSubtitleArchiveName(name string) bool {
	normalized := strings.ReplaceAll(name, `\`, "/")
	if strings.TrimSpace(normalized) == "" || strings.HasPrefix(normalized, "/") {
		return false
	}
	if len(normalized) >= 2 && normalized[1] == ':' &&
		((normalized[0] >= 'a' && normalized[0] <= 'z') || (normalized[0] >= 'A' && normalized[0] <= 'Z')) {
		return false
	}
	for _, segment := range strings.Split(normalized, "/") {
		if segment == ".." {
			return false
		}
	}
	return true
}

func readSubtitleBounded(reader io.Reader, maximum int) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(reader, int64(maximum)+1))
	if err != nil {
		return nil, errSubtitleFileUnsupported
	}
	if len(data) > maximum {
		return nil, errSubtitleFileTooLarge
	}
	return data, nil
}
