package streamprobeworker

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"net/url"
	"os/exec"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

var (
	validHeaderName = regexp.MustCompile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
	httpStatusError = regexp.MustCompile(`(?i)(?:http error|server returned)\s+([45][0-9]{2})\b`)
)

type FFprobeRunner struct {
	Path       string
	Timeout    time.Duration
	HTTPClient *http.Client
}

type ffprobeDocument struct {
	Streams []ffprobeStream `json:"streams"`
	Format  ffprobeFormat   `json:"format"`
}

type ffprobeFormat struct {
	Name     string `json:"format_name"`
	Size     string `json:"size"`
	Duration string `json:"duration"`
}

type ffprobeStream struct {
	Index         int    `json:"index"`
	CodecType     string `json:"codec_type"`
	CodecName     string `json:"codec_name"`
	Width         int    `json:"width"`
	Height        int    `json:"height"`
	AverageRate   string `json:"avg_frame_rate"`
	NominalRate   string `json:"r_frame_rate"`
	ChannelLayout string `json:"channel_layout"`
	Tags          struct {
		Language string `json:"language"`
		Title    string `json:"title"`
	} `json:"tags"`
	Disposition struct {
		AttachedPicture int `json:"attached_pic"`
		Default         int `json:"default"`
		Forced          int `json:"forced"`
		HearingImpaired int `json:"hearing_impaired"`
		VisualImpaired  int `json:"visual_impaired"`
		Comment         int `json:"comment"`
		Original        int `json:"original"`
	} `json:"disposition"`
}

// decodeFFprobeDocument reads ffprobe's JSON. Output cut off by the stdout cap (a file with
// hundreds of streams) still yields every stream that arrived whole, so the video facts
// survive; complete is false and the caller drops the incomplete track list.
func decodeFFprobeDocument(payload []byte) (document ffprobeDocument, complete bool, err error) {
	if err = json.Unmarshal(payload, &document); err == nil {
		return document, true, nil
	}
	document = ffprobeDocument{}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	if token, tokenErr := decoder.Token(); tokenErr != nil || token != json.Delim('{') {
		return document, false, err
	}
	for decoder.More() {
		key, keyErr := decoder.Token()
		if keyErr != nil {
			return document, false, nil
		}
		switch key {
		case "streams":
			if token, tokenErr := decoder.Token(); tokenErr != nil || token != json.Delim('[') {
				return document, false, nil
			}
			for decoder.More() {
				var stream ffprobeStream
				if decoder.Decode(&stream) != nil {
					return document, false, nil
				}
				document.Streams = append(document.Streams, stream)
			}
			if _, tokenErr := decoder.Token(); tokenErr != nil {
				return document, false, nil
			}
		case "format":
			if decoder.Decode(&document.Format) != nil {
				return document, false, nil
			}
		default:
			var skip json.RawMessage
			if decoder.Decode(&skip) != nil {
				return document, false, nil
			}
		}
	}
	return document, false, nil
}

type cappedBuffer struct {
	buffer bytes.Buffer
	limit  int
}

func (b *cappedBuffer) Write(value []byte) (int, error) {
	written := len(value)
	remaining := b.limit - b.buffer.Len()
	if remaining > 0 {
		if len(value) > remaining {
			value = value[:remaining]
		}
		_, _ = b.buffer.Write(value)
	}
	return written, nil
}

func (b *cappedBuffer) Bytes() []byte  { return b.buffer.Bytes() }
func (b *cappedBuffer) String() string { return b.buffer.String() }

func (r *FFprobeRunner) Probe(ctx context.Context, job probecontract.Job) (*probecontract.ProbeResult, string) {
	parsed, err := url.ParseRequestURI(strings.TrimSpace(job.StreamURL))
	if err != nil || parsed.Host == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") {
		return nil, "unsupported_url"
	}
	probeCtx, cancel := context.WithTimeout(ctx, r.Timeout)
	defer cancel()
	args := []string{
		"-v", "error", "-hide_banner",
		"-rw_timeout", strconv.FormatInt(r.Timeout.Microseconds(), 10),
		"-analyzeduration", "10000000", "-probesize", "10000000",
	}
	headerBlock, ok := ffprobeHeaderBlock(job.Headers)
	if !ok {
		return nil, "probe_failed"
	} else if headerBlock != "" {
		args = append(args, "-headers", headerBlock)
	}
	// Every stream, not only video: the audio and subtitle tracks' languages,
	// names and flags are what a TV can't read for itself (AVPlay reports none
	// for subtitles). Attachments (fonts) add only an index and a type.
	args = append(args,
		"-show_entries", "stream=index,codec_type,codec_name,width,height,avg_frame_rate,r_frame_rate,channel_layout"+
			":stream_tags=language,title"+
			":stream_disposition=attached_pic,default,forced,hearing_impaired,visual_impaired,comment,original"+
			":format=format_name,size,duration",
		"-of", "json", job.StreamURL,
	)
	command := exec.CommandContext(probeCtx, r.Path, args...)
	var stdout, stderr cappedBuffer
	// Each stream is ~400 bytes of JSON; 1 MB covers ~2,500. Past it the video facts still count.
	stdout.limit = 1 << 20
	stderr.limit = 8 << 10
	command.Stdout = &stdout
	command.Stderr = &stderr
	if err := command.Run(); err != nil {
		return nil, classifyProbeFailure(probeCtx, stderr.String())
	}
	document, complete, err := decodeFFprobeDocument(stdout.Bytes())
	if err != nil {
		return nil, "invalid_data"
	}
	result, formatName, err := summarizeFFprobe(document, complete)
	if err != nil {
		return nil, "invalid_data"
	}
	if result.Width == 0 && result.Height == 0 && result.FrameRateFPS == nil {
		return nil, "no_video_stream"
	}
	if result.SizeBytes == nil && !streamingContainer(formatName, parsed.Path) {
		result.SizeBytes = r.contentLength(probeCtx, job)
	}
	if complete && !streamingContainer(formatName, parsed.Path) && !probecontract.HasUsableFullTextSubtitle(result.Tracks) {
		result.SpeechTiming = r.speechTiming(probeCtx, job, headerBlock, result, document)
	}
	return result, ""
}

func ffprobeHeaderBlock(headers map[string]string) (string, bool) {
	keys := make([]string, 0, len(headers))
	for key := range headers {
		keys = append(keys, key)
	}
	sort.Slice(keys, func(i, j int) bool { return strings.ToLower(keys[i]) < strings.ToLower(keys[j]) })
	var result strings.Builder
	for _, rawKey := range keys {
		key := strings.TrimSpace(rawKey)
		value := strings.TrimSpace(headers[rawKey])
		if !validHeaderName.MatchString(key) || strings.ContainsAny(value, "\r\n") {
			return "", false
		}
		result.WriteString(key)
		result.WriteString(": ")
		result.WriteString(value)
		result.WriteString("\r\n")
	}
	return result.String(), true
}

func parseFFprobeResult(payload []byte) (*probecontract.ProbeResult, string, error) {
	document, complete, err := decodeFFprobeDocument(payload)
	if err != nil {
		return nil, "", err
	}
	return summarizeFFprobe(document, complete)
}

func summarizeFFprobe(document ffprobeDocument, complete bool) (*probecontract.ProbeResult, string, error) {
	best := -1
	bestArea := int64(0)
	var tracks []probecontract.ProbeTrack
	for index, stream := range document.Streams {
		switch stream.CodecType {
		case "audio", "subtitle":
			kind := probecontract.ProbeTrackAudio
			if stream.CodecType == "subtitle" {
				kind = probecontract.ProbeTrackSubtitle
			}
			tracks = append(tracks, probecontract.ProbeTrack{
				Index: stream.Index, Kind: kind, Codec: stream.CodecName,
				Language: stream.Tags.Language, Title: stream.Tags.Title,
				Default: stream.Disposition.Default != 0, Forced: stream.Disposition.Forced != 0,
				HearingImpaired: stream.Disposition.HearingImpaired != 0,
				VisualImpaired:  stream.Disposition.VisualImpaired != 0, Commentary: stream.Disposition.Comment != 0,
			})
			continue
		case "video":
		default:
			// Data, timecode and attachment streams (and untyped ones) never supply the video facts.
			continue
		}
		if stream.Disposition.AttachedPicture != 0 {
			continue
		}
		area := int64(stream.Width) * int64(stream.Height)
		if best == -1 || area > bestArea {
			best, bestArea = index, area
		}
	}
	// A cut-off list would mislabel tracks by index; better none. A list too large to post
	// loses its titles, then itself.
	if !complete {
		tracks = nil
	}
	tracks = probecontract.FitProbeTracks(tracks)
	if best == -1 {
		if !complete {
			return nil, document.Format.Name, errors.New("ffprobe output ended before any video stream")
		}
		return &probecontract.ProbeResult{Tracks: tracks}, document.Format.Name, nil
	}
	stream := document.Streams[best]
	result := &probecontract.ProbeResult{
		Width: stream.Width, Height: stream.Height,
		FrameRateFPS: parseFrameRate(stream.AverageRate, stream.NominalRate),
		Tracks:       tracks,
	}
	if size, err := strconv.ParseInt(strings.TrimSpace(document.Format.Size), 10, 64); err == nil &&
		size > 0 && size <= 1<<50 && !streamingContainer(document.Format.Name, "") {
		result.SizeBytes = &size
	}
	return result, document.Format.Name, nil
}

func parseFrameRate(values ...string) *float64 {
	for _, value := range values {
		parts := strings.Split(strings.TrimSpace(value), "/")
		var rate float64
		var err error
		switch len(parts) {
		case 1:
			rate, err = strconv.ParseFloat(parts[0], 64)
		case 2:
			var numerator, denominator float64
			numerator, err = strconv.ParseFloat(parts[0], 64)
			if err == nil {
				denominator, err = strconv.ParseFloat(parts[1], 64)
				if err == nil && denominator != 0 {
					rate = numerator / denominator
				} else if denominator == 0 {
					err = errors.New("zero denominator")
				}
			}
		default:
			err = errors.New("invalid frame rate")
		}
		if err == nil && rate > 0 && rate <= 240 && !math.IsNaN(rate) && !math.IsInf(rate, 0) {
			rate = math.Round(rate*1000) / 1000
			return &rate
		}
	}
	return nil
}

func streamingContainer(formatName, path string) bool {
	value := strings.ToLower(formatName + "," + path)
	for _, marker := range []string{"hls", "dash", "m3u8", "rtsp", "smoothstreaming"} {
		if strings.Contains(value, marker) {
			return true
		}
	}
	return false
}

func classifyProbeFailure(ctx context.Context, stderr string) string {
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return "timeout"
	}
	message := strings.ToLower(stderr)
	if match := httpStatusError.FindStringSubmatch(message); len(match) == 2 {
		return "http_" + match[1]
	}
	switch {
	case strings.Contains(message, "server returned"), strings.Contains(message, "http error"):
		return "http_error"
	case strings.Contains(message, "connection refused"), strings.Contains(message, "network is unreachable"),
		strings.Contains(message, "name or service not known"), strings.Contains(message, "no route to host"):
		return "unreachable"
	case strings.Contains(message, "invalid data"):
		return "invalid_data"
	default:
		return "probe_failed"
	}
}

func (r *FFprobeRunner) contentLength(ctx context.Context, job probecontract.Job) *int64 {
	if r.HTTPClient == nil {
		return nil
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodHead, job.StreamURL, nil)
	if err != nil {
		return nil
	}
	for key, value := range job.Headers {
		if validHeaderName.MatchString(strings.TrimSpace(key)) && !strings.ContainsAny(value, "\r\n") {
			request.Header.Set(key, value)
		}
	}
	response, err := r.HTTPClient.Do(request)
	if err != nil {
		return nil
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 || response.ContentLength <= 0 ||
		response.ContentLength > 1<<50 || streamingContentType(response.Header.Get("Content-Type")) {
		return nil
	}
	value := response.ContentLength
	return &value
}

func streamingContentType(value string) bool {
	value = strings.ToLower(value)
	return strings.Contains(value, "mpegurl") || strings.Contains(value, "dash+xml")
}
