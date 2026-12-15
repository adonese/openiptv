// Synthetic Matroska headers for tests: the start of a file as a muxer writes it (EBML header,
// Segment, Void, Info, Tracks, then a Cluster), no provider data.
const ids = {EBML: 0x1A45DFA3, DocType: 0x4282, Segment: 0x18538067, Void: 0xEC, Info: 0x1549A966,
  TimecodeScale: 0x2AD7B1, Tracks: 0x1654AE6B, TrackEntry: 0xAE, TrackNumber: 0xD7, TrackUID: 0x73C5, TrackType: 0x83,
  CodecID: 0x86, Name: 0x536E, Language: 0x22B59C, LanguageBCP47: 0x22B59D, FlagDefault: 0x88, FlagForced: 0x55AA,
  FlagHearingImpaired: 0x55AB, FlagCommentary: 0x55AF, Video: 0xE0, PixelWidth: 0xB0, PixelHeight: 0xBA, Cluster: 0x1F43B675,
  Timecode: 0xE7};

function idBytes(id) {
  const out = [];
  for (let v = id; v > 0; v = Math.floor(v / 256)) out.unshift(v & 0xFF);
  return out;
}
function size(n, unknown) {
  if (unknown) return [0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF];
  for (let length = 1; length <= 8; length++) {
    if (n < 2 ** (7 * length) - 1) {
      const out = [];
      for (let i = 0, v = n; i < length; i++, v = Math.floor(v / 256)) out.unshift(v & 0xFF);
      out[0] |= 0x80 >> (length - 1);
      return out;
    }
  }
  throw new Error("too large");
}
const concat = parts => parts.reduce((all, p) => all.concat(Array.from(p)), []);
const el = (id, payload, unknown) => concat([idBytes(id), size(payload.length, unknown), payload]);
const uint = n => { const out = []; do { out.unshift(n & 0xFF); n = Math.floor(n / 256); } while (n > 0); return out; };
const str = s => Array.from(Buffer.from(s, "utf8"));

const types = {video: 1, audio: 2, text: 17};
const codecs = {video: "V_MPEGH/ISO/HEVC", audio: "A_EAC3", text: "S_TEXT/UTF8"};

// tracks: [{type, codec?, language?, bcp47?, name?, default?, forced?, hearing?, commentary?}].
// `language: null` leaves the element out (Matroska then means "eng").
function mkv(tracks, {clusterFirst = false, unknownSegment = true, pad = 40} = {}) {
  const entries = tracks.map((t, i) => el(ids.TrackEntry, concat([
    el(ids.TrackNumber, uint(i + 1)), el(ids.TrackUID, uint(1000 + i)), el(ids.TrackType, uint(types[t.type])),
    el(ids.CodecID, str(t.codec || codecs[t.type])),
    t.language === null ? [] : el(ids.Language, str(t.language || "und")),
    t.bcp47 ? el(ids.LanguageBCP47, str(t.bcp47)) : [],
    t.name ? el(ids.Name, str(t.name)) : [],
    el(ids.FlagDefault, uint(t.default ? 1 : 0)),
    t.forced ? el(ids.FlagForced, uint(1)) : [], t.hearing ? el(ids.FlagHearingImpaired, uint(1)) : [],
    t.commentary ? el(ids.FlagCommentary, uint(1)) : [],
    t.type === "video" ? el(ids.Video, concat([el(ids.PixelWidth, uint(3840)), el(ids.PixelHeight, uint(1920))])) : []
  ])));
  const cluster = el(ids.Cluster, el(ids.Timecode, uint(0)));
  const body = concat([el(ids.Void, new Array(pad).fill(0)), el(ids.Info, el(ids.TimecodeScale, uint(1000000))),
    ...(clusterFirst ? [cluster, el(ids.Tracks, concat(entries))] : [el(ids.Tracks, concat(entries)), cluster])]);
  return Uint8Array.from(concat([el(ids.EBML, el(ids.DocType, str("matroska"))), el(ids.Segment, body, unknownSegment)]));
}

// The Slow Horses layout seen on the QN85D (ffprobe of the provider copy), shortened: video 0,
// audio 1-2, then English Forced (default) first, English, English SDH, Arabic, a regional
// Spanish and a Chinese script variant.
const slowHorses = [
  {type: "video", language: "eng", default: true},
  {type: "audio", language: "eng", default: true}, {type: "audio", language: "spa", name: "Latin American", codec: "A_AC3"},
  {type: "text", language: "eng", name: "Forced", default: true, forced: true},
  {type: "text", language: "eng"}, {type: "text", language: "eng", name: "SDH", hearing: true},
  {type: "text", language: "ara"}, {type: "text", language: "spa", name: "Latin American"},
  {type: "text", language: "chi", name: "Mandarin Chinese Simplified"}
];

module.exports = {mkv, slowHorses};
