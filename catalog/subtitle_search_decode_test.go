package main

import (
	"archive/zip"
	"bytes"
	"compress/gzip"
	"encoding/binary"
	"errors"
	"fmt"
	"reflect"
	"strings"
	"testing"
	"unicode/utf16"

	"golang.org/x/text/encoding/charmap"
)

const decodeSampleSRT = "1\n00:00:01,000 --> 00:00:02,000\nHello.\n"

func zipSubtitlePayload(t *testing.T, entries ...[2]string) []byte {
	t.Helper()
	var buffer bytes.Buffer
	archive := zip.NewWriter(&buffer)
	for _, entry := range entries {
		writer, err := archive.Create(entry[0])
		if err != nil {
			t.Fatal(err)
		}
		if _, err := writer.Write([]byte(entry[1])); err != nil {
			t.Fatal(err)
		}
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	return buffer.Bytes()
}

func gzipSubtitlePayload(t *testing.T, data []byte) []byte {
	t.Helper()
	var buffer bytes.Buffer
	writer := gzip.NewWriter(&buffer)
	if _, err := writer.Write(data); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	return buffer.Bytes()
}

func utf16SubtitlePayload(text string, order binary.ByteOrder) []byte {
	out := []byte{0xff, 0xfe}
	if order == binary.BigEndian {
		out = []byte{0xfe, 0xff}
	}
	for _, unit := range utf16.Encode([]rune(text)) {
		out = order.(binary.AppendByteOrder).AppendUint16(out, unit)
	}
	return out
}

func legacySubtitlePayload(t *testing.T, encoding *charmap.Charmap, text string) []byte {
	t.Helper()
	encoded, err := encoding.NewEncoder().Bytes([]byte(text))
	if err != nil {
		t.Fatal(err)
	}
	return encoded
}

func TestDecodeSubtitlePayloadReadsArchivesAndCharsets(t *testing.T) {
	timed := func(text string) string { return "1\r\n00:00:01,000 --> 00:00:02,000\r\n" + text + "\r\n" }
	arabic := "مرحبا بك، كيف حالك؟"
	for name, tc := range map[string]struct {
		payload  []byte
		fileName string
		language string
		want     string
	}{
		"plain":           {[]byte(decodeSampleSRT), "a.srt", "en", "Hello."},
		"name unknown":    {[]byte(decodeSampleSRT), "download", "en", "Hello."},
		"utf-8 bom":       {append([]byte{0xef, 0xbb, 0xbf}, decodeSampleSRT...), "a.srt", "en", "Hello."},
		"utf-16 le":       {utf16SubtitlePayload(timed("Ünïcode 😀"), binary.LittleEndian), "a.srt", "en", "Ünïcode 😀"},
		"utf-16 be":       {utf16SubtitlePayload(timed(arabic), binary.BigEndian), "a.srt", "ar", arabic},
		"gzip":            {gzipSubtitlePayload(t, []byte(decodeSampleSRT)), "a.srt.gz", "en", "Hello."},
		"cp1256 arabic":   {legacySubtitlePayload(t, charmap.Windows1256, timed(arabic)), "a.srt", "ar", arabic},
		"cp1256 persian":  {legacySubtitlePayload(t, charmap.Windows1256, timed("سلام")), "a.srt", "fa", "سلام"},
		"cp1256 urdu tag": {legacySubtitlePayload(t, charmap.Windows1256, timed("پاکستان")), "a.srt", "ur-PK", "پاکستان"},
		"cp1252":          {legacySubtitlePayload(t, charmap.Windows1252, timed("Café déjà vu — «oui»")), "a.srt", "fr", "Café déjà vu — «oui»"},
		"zip prefers srt": {zipSubtitlePayload(t, [2]string{"readme.txt", "hi"}, [2]string{"a.vtt", "WEBVTT\n\n00:01.000 --> 00:02.000\nFrom VTT."},
			[2]string{"Subs/b.SRT", timed("From SRT.")}), "x.zip", "en", "From SRT."},
		"zip webvtt only":  {zipSubtitlePayload(t, [2]string{"dir/", ""}, [2]string{"a.vtt", "WEBVTT\n\n00:01.000 --> 00:02.000\nFrom VTT."}), "x.zip", "en", "From VTT."},
		"webvtt named srt": {[]byte("WEBVTT\n\n00:01.000 --> 00:02.000\nHello."), "a.srt", "en", "Hello."},
	} {
		cues, err := decodeSubtitlePayload(tc.payload, tc.fileName, tc.language)
		if err != nil || len(cues) != 1 || cues[0] != (subtitleCue{StartMS: 1000, EndMS: 2000, Text: tc.want}) {
			t.Errorf("%s: cues=%+v err=%v", name, cues, err)
		}
	}
	// The same bytes read as Western European are not Arabic.
	cues, err := decodeSubtitlePayload(legacySubtitlePayload(t, charmap.Windows1256, timed(arabic)), "a.srt", "en")
	if err != nil || len(cues) != 1 || cues[0].Text == arabic {
		t.Fatalf("cp1256 bytes for an English request: %+v %v", cues, err)
	}
}

func TestDecodeSubtitlePayloadRefusesUnsafeOrUnreadableFiles(t *testing.T) {
	var many [][2]string
	for index := range maximumSubtitleArchiveEntries + 1 {
		many = append(many, [2]string{fmt.Sprintf("%d.txt", index), "x"})
	}
	huge := strings.Repeat("a", maximumSubtitleExpandedBytes+1)
	for name, tc := range map[string]struct {
		payload []byte
		want    error
	}{
		"parent path":       {zipSubtitlePayload(t, [2]string{"../evil.srt", decodeSampleSRT}), errSubtitleFileUnsupported},
		"backslash parent":  {zipSubtitlePayload(t, [2]string{`subs\..\..\evil.srt`, decodeSampleSRT}), errSubtitleFileUnsupported},
		"absolute path":     {zipSubtitlePayload(t, [2]string{"/etc/evil.srt", decodeSampleSRT}), errSubtitleFileUnsupported},
		"drive path":        {zipSubtitlePayload(t, [2]string{"C:/evil.srt", decodeSampleSRT}), errSubtitleFileUnsupported},
		"unsafe beside srt": {zipSubtitlePayload(t, [2]string{"a.srt", decodeSampleSRT}, [2]string{"../b.txt", "x"}), errSubtitleFileUnsupported},
		"too many entries":  {zipSubtitlePayload(t, many...), errSubtitleFileUnsupported},
		"no subtitle entry": {zipSubtitlePayload(t, [2]string{"a.txt", decodeSampleSRT}), errSubtitleFileUnsupported},
		"zip bomb":          {zipSubtitlePayload(t, [2]string{"a.srt", huge}), errSubtitleFileTooLarge},
		"gzip bomb":         {gzipSubtitlePayload(t, []byte(huge)), errSubtitleFileTooLarge},
		"broken gzip":       {[]byte{0x1f, 0x8b, 0x08, 0x00, 0x01}, errSubtitleFileUnsupported},
		"raw too large":     {make([]byte, maximumSubtitleDownloadBytes+1), errSubtitleFileTooLarge},
		"no timings":        {[]byte("just some text\nand more"), errSubtitleFileUnsupported},
		"nul bytes":         {[]byte(strings.Replace(decodeSampleSRT, "Hello", "He\x00llo", 1)), errSubtitleFileUnsupported},
		"bad utf-8 bom":     {append([]byte{0xef, 0xbb, 0xbf}, 0xff, 0xfe, 0xfd), errSubtitleFileUnsupported},
		"odd utf-16":        {[]byte{0xff, 0xfe, 0x41, 0x00, 0x42}, errSubtitleFileUnsupported},
		"lone surrogate":    {[]byte{0xff, 0xfe, 0x00, 0xdc, 0x41, 0x00}, errSubtitleFileUnsupported},
		"only ads":          {[]byte("1\n00:00:01,000 --> 00:00:02,000\nDownloaded from osdb.link/abc\n"), errSubtitleFileUnsupported},
	} {
		if cues, err := decodeSubtitlePayload(tc.payload, "a.srt", "en"); !errors.Is(err, tc.want) {
			t.Errorf("%s: cues=%d err=%v, want %v", name, len(cues), err, tc.want)
		}
	}
}

func TestConvertWebVTTToSubRipKeepsOnlyCues(t *testing.T) {
	vtt := "WEBVTT - Kind: captions\n\nNOTE a comment\nspanning lines\n\nSTYLE\n::cue { color: yellow }\n\n" +
		"intro\n00:00:01.500 --> 00:00:03.000 position:10% align:start\n<v Narrator>Long ago &amp; far away</v>\n<c.yellow>in a galaxy</c>\n\n" +
		"01:02:03.004 --> 01:02:04.5\n<i>Second</i> <00:00:02.000>cue\n\n00:00:05.000 --> 00:00:06.000\n\n" +
		"00:61.000 --> 00:62.000\nbad minutes\n"
	cues, err := decodeSubtitlePayload([]byte(vtt), "a.vtt", "en")
	want := []subtitleCue{
		{StartMS: 1500, EndMS: 3000, Text: "Long ago & far away\nin a galaxy"},
		{StartMS: 3_723_004, EndMS: 3_724_500, Text: "<i>Second</i> cue"},
	}
	if err != nil || !reflect.DeepEqual(cues, want) {
		t.Fatalf("cues=%+v err=%v", cues, err)
	}
	if got := formatSubRip(cues); !strings.HasPrefix(got, "1\n00:00:01,500 --> 00:00:03,000\nLong ago & far away\n") {
		t.Fatalf("SubRip=%q", got)
	}
}
