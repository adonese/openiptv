package streamprobeworker

import (
	"context"
	"encoding/binary"
	"math"
	"net/http"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	vad "github.com/rolandhe/go-vad"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

const (
	audioWindowSec  = 40
	sampleRate      = 8000
	frameMS         = 20
	samplesPerFrame = sampleRate * frameMS / 1000
)

// Only existing, scheduled probes may open the VOD. Keep optional work inside the
// original probe deadline and skip high-bitrate or non-seekable sources.
func (r *FFprobeRunner) speechTiming(ctx context.Context, job probecontract.Job, headers string,
	result *probecontract.ProbeResult, document ffprobeDocument) *probecontract.SpeechTiming {
	switch strings.Split(document.Format.Name, ",")[0] {
	case "matroska", "webm", "mov", "mp4":
	default:
		return nil
	}
	duration, err := strconv.ParseFloat(document.Format.Duration, 64)
	if err != nil || !(duration >= 180 && duration <= probecontract.MaximumSpeechTimingMS/1000) || result.SizeBytes == nil ||
		float64(*result.SizeBytes)/duration*(2*audioWindowSec) > 128<<20 {
		return nil
	}
	track := speechTrack(document.Streams)
	if track == nil || r.HTTPClient == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	if !r.seekable(ctx, job, *result.SizeBytes) {
		return nil
	}

	// Space the windows well apart. On long episodes skip the title sequence, while
	// staying close enough to the beginning to work with short programmes as well.
	first, second := 190, 350
	if duration < float64(second+audioWindowSec+5) {
		first, second = int(duration/6), int(duration*0.73)
	}
	if second-first-audioWindowSec < 60 || second+audioWindowSec > int(duration) {
		return nil
	}
	timing := &probecontract.SpeechTiming{TrackIndex: track.Index, DurationMS: int64(math.Round(duration * 1000))}
	for _, start := range []int{first, second} {
		spans := r.speechWindow(ctx, job.StreamURL, headers, *track, start)
		if len(spans) < 5 {
			return nil
		}
		timing.Spans = append(timing.Spans, spans...)
	}
	return probecontract.ValidSpeechTiming(timing, result.Tracks)
}

func speechTrack(streams []ffprobeStream) *ffprobeStream {
	var best *ffprobeStream
	bestScore := -1
	for i := range streams {
		s := &streams[i]
		title := strings.ToLower(s.Tags.Title)
		if s.CodecType != "audio" || s.Disposition.Comment != 0 || s.Disposition.VisualImpaired != 0 ||
			strings.Contains(title, "commentary") || strings.Contains(title, "audio description") {
			continue
		}
		score := 2*s.Disposition.Default + s.Disposition.Original
		if score > bestScore {
			best, bestScore = s, score
		}
	}
	return best
}

func (r *FFprobeRunner) seekable(ctx context.Context, job probecontract.Job, size int64) bool {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, job.StreamURL, nil)
	if err != nil {
		return false
	}
	// Header values were validated before ffprobe ran. A matching 206 confirms the
	// server honours byte ranges before ffmpeg seeks into a potentially large file.
	for key, value := range job.Headers {
		req.Header.Set(key, value)
	}
	req.Header.Set("Range", "bytes=0-0")
	resp, err := r.HTTPClient.Do(req)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	return resp.StatusCode == http.StatusPartialContent &&
		resp.Header.Get("Content-Range") == "bytes 0-0/"+strconv.FormatInt(size, 10)
}

func (r *FFprobeRunner) speechWindow(ctx context.Context, url, headers string, track ffprobeStream, start int) []probecontract.SpeechTimingSpan {
	args := []string{"-nostdin", "-v", "error", "-protocol_whitelist", "http,https,tcp,tls",
		"-rw_timeout", "5000000", "-threads", "1", "-ss", strconv.Itoa(start)}
	if headers != "" {
		args = append(args, "-headers", headers)
	}
	// Accurate input seeking rebases the timestamps to the requested media position.
	// Fill initial/interior gaps and trim any samples before zero so sample n stays
	// on the media clock, including files whose presentation timestamps start nonzero.
	filter := "aresample=8000:async=1:first_pts=0"
	switch track.ChannelLayout {
	case "3.0", "5.0", "5.0(side)", "5.1", "5.1(side)", "7.1":
		filter = "pan=mono|c0=FC," + filter
	}
	args = append(args, "-i", url, "-map", "0:"+strconv.Itoa(track.Index), "-vn", "-sn", "-dn",
		"-af", filter, "-ac", "1", "-ar", "8000", "-t", strconv.Itoa(audioWindowSec), "-f", "s16le", "pipe:1")
	ffmpeg := filepath.Join(filepath.Dir(r.Path), "ffmpeg")
	cmd := exec.CommandContext(ctx, ffmpeg, args...)
	maxBytes := audioWindowSec * sampleRate * 2
	pcm := cappedBuffer{limit: maxBytes + 1}
	cmd.Stdout = &pcm
	if err := cmd.Run(); err != nil || len(pcm.Bytes()) != maxBytes {
		return nil
	}
	return speechSpans(pcm.Bytes(), int64(start)*1000)
}

func speechSpans(pcm []byte, startMS int64) []probecontract.SpeechTimingSpan {
	detector := vad.New()
	detector.SetSampleRate(vad.SampleRate8k)
	detector.SetMode(vad.ModeVeryAggressive)
	var frame [samplesPerFrame]int16
	var spans []probecontract.SpeechTimingSpan
	for i := 0; i+2*len(frame) <= len(pcm); i += 2 * len(frame) {
		for j := range frame {
			frame[j] = int16(binary.LittleEndian.Uint16(pcm[i+2*j:]))
		}
		voice, err := detector.Process(frame[:])
		if err != nil {
			return nil
		}
		if voice != vad.ResultVoice {
			continue
		}
		at := startMS + int64(i/(2*len(frame)))*frameMS
		if last := len(spans) - 1; last >= 0 && at-spans[last][1] <= 240 {
			spans[last][1] = at + frameMS
		} else {
			spans = append(spans, probecontract.SpeechTimingSpan{at, at + frameMS})
		}
	}
	dialogue := spans[:0]
	for _, span := range spans {
		duration := span[1] - span[0]
		if duration >= 160 && duration <= 20000 {
			dialogue = append(dialogue, span)
		}
	}
	return dialogue
}
