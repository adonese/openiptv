# Android playback fixtures

The files here are small, generated inputs for local playback tests. They contain no provider recordings. The commands in this guide describe how to recreate selected samples in a temporary directory with FFmpeg.

`live-eof.ts` contains one second of synthetic black video and silent audio.
The live recovery device test serves it without Content-Length and closes the
HTTP response to reproduce an unexpected live-stream EOF without a provider.

The eight-second `live-stall.ts` variant lets `LiveStreamRecoveryDeviceTest` keep the socket open and test recovery before the connection closes. Use `-t 8` and the corresponding output name in the same command.

```sh
ffmpeg -f lavfi -i color=c=black:s=160x90:r=10 \
  -f lavfi -i anullsrc=r=48000:cl=stereo -t 1 \
  -c:v libx264 -preset ultrafast -g 10 -c:a aac -b:a 32k \
  -f mpegts live-eof.ts
```

`saved-resume.mp4` contains 120 seconds of synthetic lime video, without audio.
`SavedSeriesPlaybackJourneyTest` serves it from loopback with HTTP byte ranges,
then checks the actual video surface color and advancing playback position after
clicking Resume. Its 55-second saved checkpoint rewinds to 45 seconds normally.
The lime frame distinguishes decoded video from an empty player or audio-only
playback. The source is generated, contains no provider media, and is about 26 KiB.

Generate it with:

```sh
ffmpeg -f lavfi -i color=c=lime:s=160x90:r=10 -t 120 -an \
  -c:v libx264 -preset ultrafast -g 10 -pix_fmt yuv420p \
  -movflags +faststart saved-resume.mp4
```

`dolby-silence.ac3` and `dolby-silence.eac3` contain eight synthetic silent
5.1 frames. `ResilientAc3ReaderTest` damages copies in memory to test reserved
headers, payload truncation, checksums and resynchronization across PES boundaries.
`dolby-ac3.ts` contains three seconds of synthetic lime video and stereo AC-3;
it verifies both progressive TS and HLS extractor wiring.

```sh
for codec in ac3 eac3; do
  ffmpeg -f lavfi -i anullsrc=r=48000:cl=5.1 -t 0.256 \
    -c:a "$codec" -b:a 384k -f "$codec" "dolby-silence.$codec"
done
ffmpeg -f lavfi -i color=c=lime:s=160x90:r=10 \
  -f lavfi -i anullsrc=r=48000:cl=stereo -t 3 \
  -c:v libx264 -preset ultrafast -g 10 -c:a ac3 -b:a 192k -f mpegts dolby-ac3.ts
```

`buffer-stall.ts` contains two seconds of synthetic test-pattern video and only
160 ms of AAC audio. The full-buffer regression repeats its video packets after
the audio stops, forcing real Media3 sample queues to reach the unchanged 48 MiB
Fire TV target. It checks recovery from the actual watchdog error, sample release,
non-overlapping HTTP loads, and the five-retry limit.

```sh
ffmpeg -f lavfi -i testsrc2=size=160x90:rate=30 \
  -f lavfi -t 0.16 -i anullsrc=r=48000:cl=stereo -t 2 \
  -c:v libx264 -preset ultrafast -crf 0 -g 15 -c:a aac -b:a 64k \
  -f mpegts buffer-stall.ts
```

All fixtures are generated; no provider recordings or credentials are included.

`playback-thumbnail.mp4` is a generated 1280x720, 120-second lime video with a
blue quarter-width stripe and no audio (about 173 KiB). The thumbnail journey
test captures the real player surface, checks the saved JPEG dimensions/color,
and verifies that it remains available after closing playback. The stripe also
distinguishes a useful frame from blank decoder output.

Generate it with:

```sh
ffmpeg -f lavfi -i color=c=lime:s=1280x720:r=5 \
  -vf drawbox=x=0:y=0:w=320:h=720:color=blue:t=fill -t 120 -an \
  -c:v libx264 -threads 1 -preset ultrafast -g 10 -crf 28 \
  -pix_fmt yuv420p -movflags +faststart playback-thumbnail.mp4
```

`subtitle-34-tracks.mkv` contains 30 seconds of synthetic 160x90 black video,
English AAC audio and 34 SubRip tracks. Arabic is the default, with Greek just
before English. Each track's single cue names its index and language ("TRACK 09
eng"). `ContainerHeaderReaderTest` reads its header for Other versions (about
139 KiB, generated, no provider media). Generate it with:

```sh
langs="ara bul bos cze srp dan hrv ger gre eng spa est baq per fin fre heb hun ind ita jpn kor mac may dut nor por pol por rum rus slv tur chi"
i=0; inputs=(); maps=(); meta=()
for l in $langs; do
  printf '1\n00:00:00,000 --> 00:00:30,000\nTRACK %02d %s\n' $i $l > $i.srt
  inputs+=(-i $i.srt); maps+=(-map $((i+2)):0)
  [ $i -eq 0 ] && d=default || d=0
  meta+=(-metadata:s:s:$i language=$l -disposition:s:$i $d); i=$((i+1))
done
ffmpeg -nostdin -f lavfi -i color=c=black:s=160x90:r=10:d=30 -f lavfi -i sine=frequency=440:duration=30 \
  "${inputs[@]}" -map 0:v -map 1:a "${maps[@]}" -c:v libx264 -preset ultrafast -pix_fmt yuv420p \
  -c:a aac -b:a 32k -metadata:s:a:0 language=eng -c:s srt \
  -disposition:v:0 default -disposition:a:0 default "${meta[@]}" subtitle-34-tracks.mkv
```

`subtitle-overlap.mkv` is 31 seconds of 160x90 black video with one English
SubRip track that joins two versions of the same twelve lines, the second 300 ms
behind the first, plus a `{\an8}` sign at the top during the first pair. Media3
keeps each Matroska line's own end, so the versions show over each other at the
bottom. `EmbeddedSubtitleCaptureDeviceTest` plays it through the main player and
checks that the Subtitles dialog's check finds the 24 overlapping lines and leaves
the sign out (about 10 KiB, generated). Generate it with:

```sh
python3 - <<'PY'
def ts(ms): return "%02d:%02d:%02d,%03d" % (ms//3600000, ms//60000%60, ms//1000%60, ms%1000)
cues = [(1200, 2800, "{\\an8}SIGN")]
for k in range(12):
    a = 1000 + 2400*k
    cues += [(a, a+2000, f"Version A line {k}"), (a+300, a+2100, f"Version B line {k}")]
with open("overlap.srt", "w") as f:
    for i, (s, e, t) in enumerate(sorted(cues), 1):
        f.write(f"{i}\n{ts(s)} --> {ts(e)}\n{t}\n\n")
PY
ffmpeg -f lavfi -t 31 -i color=c=black:s=160x90:r=10 -i overlap.srt \
  -map 0 -map 1 -c:v libx264 -preset ultrafast -g 10 -pix_fmt yuv420p \
  -c:s copy -metadata:s:s:0 language=eng -metadata:s:s:0 title=English \
  subtitle-overlap.mkv
```

`saved-resume-cues-at-end.mkv` contains 120 seconds of synthetic lime video, without audio,
with a keyframe every 3 seconds. ffmpeg's Matroska muxer writes the Cues after the last
cluster. `ResumeStartDeviceTest` resumes it at 50 seconds
and checks that the player reads only the header, the Cues and the resume cluster, and starts
on the 48-second keyframe. It is about 24 KiB.

```sh
ffmpeg -f lavfi -i color=c=lime:s=160x90:r=10 -t 120 -an \
  -c:v libx264 -preset ultrafast -g 30 -pix_fmt yuv420p -bitexact \
  saved-resume-cues-at-end.mkv
```

## MP4 timed text

`subtitle-tx3g.mp4` is a 20-second MP4 with an English timed-text track. The six expected cues and their timestamps appear in [EmbeddedSubtitleCaptureDeviceTest](../java/dev/mohamed/openiptv/playback/EmbeddedSubtitleCaptureDeviceTest.kt). The test checks text capture, line breaks and timing through the main player.
