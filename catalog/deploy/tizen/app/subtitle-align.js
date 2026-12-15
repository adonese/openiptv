/* Subtitle timing from speech rhythm, ported from the Android app (SubtitleCueAlignment.kt,
 * SubtitleVersionFollow.kt, NextEpisodeSubtitlePreparation.kt, SubtitleFileCheck.kt).
 *
 * An online subtitle and the lines the stream itself shows (AVPlay's embedded track, as each
 * line appears) are compared as timelines of "someone is talking", never by their words, so
 * an English file lines up against an Arabic track. Times are milliseconds here.
 *
 * Everything lives inside `factory` with no outside references, so the same code runs on the
 * main thread (tests, fallback) and in a Blob worker on the TV (`TVSubtitleAlign.worker()`),
 * keeping the 5-10× slower CPU's main thread free while a match is searched.
 */
(function (root) {
  "use strict";

  function factory() {
    const MAX_SUBTITLE_DELAY_MS = 600000;
    const MIN_ALIGNMENT_CUES = 4;
    const MIN_ALIGNMENT_SPAN_MS = 8000;
    const MAX_ALIGNMENT_CUE_MS = 20000;
    const MIN_ALIGNMENT_CUE_MS = 120;
    const MAX_INDEXED_TIMELINE_MS = 6 * 3600000;
    const COARSE_BIN_MS = 200;
    const MEDIUM_BIN_MS = 50;
    const FINE_STEP_MS = 20;
    const ONSET_GAP_MS = 300;
    const LOCAL_WINDOW_BEFORE_MS = 60000;
    const LOCAL_WINDOW_AFTER_MS = 90000;
    const LOCAL_EXPANDED_RADIUS_MS = 180000;
    const LOCAL_MIN_PREFERRED_CUES = 14;
    const LOCAL_MAX_CUES = 70;
    const LOCAL_MAX_SPAN_MS = 240000;
    const CLUSTER_BREAK_GAP_MS = 90000;
    const TRACKING_BEFORE_MS = 25000;
    const TRACKING_AFTER_MS = 35000;
    const GLOBAL_DISAMBIGUATION_MIN_SPAN_MS = 180000;
    const MIN_IN_BOUNDS_SPEECH_FRACTION = 0.60;
    const MIN_IN_BOUNDS_COARSE_BINS = 10;
    const SPEECH_WEIGHT = 0.72;
    const ONSET_WEIGHT = 0.28;
    const MIN_SPEECH_DICE = 0.45;
    const MIN_Z_SCORE = 3.2;
    const MIN_PEAK_MARGIN = 0.05;
    const DISTINCT_PEAK_SEPARATION_BINS = 10;
    const MAX_COARSE_PEAKS = 6;
    const REFINED_PEAKS_PER_RATE = 4;
    const ALIGNMENT_AGREEMENT_MS = 300;

    const FILM = 24000 / 1001;
    // rate = onlineMs / videoMs. A small prior keeps 1:1 unless another speed clearly fits better.
    const RATES = [
      {rate: 1, label: "", prior: 0},
      {rate: 25 / FILM, label: "23.976→25 fps", prior: 0.015},
      {rate: FILM / 25, label: "25→23.976 fps", prior: 0.015},
      {rate: 25 / 24, label: "24→25 fps", prior: 0.025},
      {rate: 24 / 25, label: "25→24 fps", prior: 0.025},
      {rate: 24 / FILM, label: "23.976→24 fps", prior: 0.028},
      {rate: FILM / 24, label: "24→23.976 fps", prior: 0.028}
    ];

    // ------------------------------------------------------------ bit sets (32-bit words)

    function popcount(v) {
      v = v - ((v >>> 1) & 0x55555555);
      v = (v & 0x33333333) + ((v >>> 2) & 0x33333333);
      return (((v + (v >>> 4)) & 0x0f0f0f0f) * 0x01010101) >>> 24;
    }

    function bitSet(bitLength, fill) {
      const length = Math.max(0, bitLength | 0);
      const count = (length + 31) >>> 5;
      const words = new Uint32Array(count);
      if (length > 0) {
        fill((from, to) => {
          from = Math.max(0, from);
          to = Math.min(length, to);
          if (from >= to) return;
          const first = from >>> 5, last = (to - 1) >>> 5;
          const firstMask = (0xffffffff << (from & 31)) >>> 0;
          const lastMask = 0xffffffff >>> (31 - ((to - 1) & 31));
          if (first === last) words[first] |= firstMask & lastMask;
          else {
            words[first] |= firstMask;
            for (let w = first + 1; w < last; w++) words[w] = 0xffffffff;
            words[last] |= lastMask;
          }
        });
      }
      const prefix = new Int32Array(count + 1);
      for (let i = 0; i < count; i++) prefix[i + 1] = prefix[i] + popcount(words[i]);
      return {
        words, bitLength: length, total: prefix[count],
        // Set bits in [start, end), clamped.
        countRange(start, end) {
          start = Math.max(0, start);
          end = Math.min(length, end);
          if (start >= end || !count) return 0;
          const first = start >>> 5, last = (end - 1) >>> 5;
          const firstMask = (0xffffffff << (start & 31)) >>> 0;
          const lastMask = 0xffffffff >>> (31 - ((end - 1) & 31));
          if (first === last) return popcount(words[first] & firstMask & lastMask);
          return popcount(words[first] & firstMask) + prefix[last] - prefix[first + 1] + popcount(words[last] & lastMask);
        },
        // Positions k in [0, bitLength) where this[k] and other[offset + k] are both set.
        andCount(other, offset) {
          const ow = other.words, on = ow.length;
          if (!count || !on || offset + length <= 0 || offset >= other.bitLength) return 0;
          const base = Math.floor(offset / 32), shift = offset - base * 32;
          const firstIndex = Math.max(0, -base - (shift === 0 ? 0 : 1));
          const lastIndex = Math.min(count - 1, on - 1 - base);
          let total = 0;
          if (shift === 0) {
            for (let i = firstIndex; i <= lastIndex; i++) total += popcount(words[i] & ow[base + i]);
          } else {
            const inverse = 32 - shift;
            for (let i = firstIndex; i <= lastIndex; i++) {
              const w = base + i;
              const lo = w >= 0 && w < on ? ow[w] >>> shift : 0;
              const hi = w + 1 >= 0 && w + 1 < on ? (ow[w + 1] << inverse) >>> 0 : 0;
              total += popcount(words[i] & (lo | hi));
            }
          }
          return total;
        }
      };
    }

    // ------------------------------------------------------------ spans

    // Spans are {startMs, endMs}. Kept, clipped and sorted the way the aligner expects.
    function cleanSpans(spans) {
      const out = [];
      for (const span of spans || []) {
        if (!span) continue;
        const start = Number(span.startMs), end0 = Number(span.endMs);
        if (!Number.isFinite(start) || !Number.isFinite(end0)) continue;
        const duration = end0 - start;
        if (start < 0 || start >= MAX_INDEXED_TIMELINE_MS || duration < MIN_ALIGNMENT_CUE_MS || duration > MAX_ALIGNMENT_CUE_MS) continue;
        const end = Math.min(end0, MAX_INDEXED_TIMELINE_MS);
        if (end > start) out.push({startMs: start, endMs: end});
      }
      return out.sort((a, b) => a.startMs - b.startMs || a.endMs - b.endMs);
    }

    function mergeSpans(sorted) {
      if (sorted.length <= 1) return sorted;
      const merged = [];
      let start = sorted[0].startMs, end = sorted[0].endMs;
      for (let i = 1; i < sorted.length; i++) {
        const next = sorted[i];
        if (next.startMs <= end) { if (next.endMs > end) end = next.endMs; }
        else { merged.push({startMs: start, endMs: end}); start = next.startMs; end = next.endMs; }
      }
      merged.push({startMs: start, endMs: end});
      return merged;
    }

    function burstStarts(sorted) {
      const starts = [];
      let previousEnd = -Infinity;
      for (const span of sorted) {
        if (!starts.length || span.startMs - previousEnd >= ONSET_GAP_MS) starts.push(span.startMs);
        if (span.endMs > previousEnd) previousEnd = span.endMs;
      }
      return starts;
    }

    function scaleSpans(spans, rate) {
      if (rate === 1) return spans;
      const out = [];
      for (const span of spans) {
        const s = Math.max(0, Math.round(span.startMs * rate));
        const e = Math.max(s + 1, Math.round(span.endMs * rate));
        if (e <= MAX_INDEXED_TIMELINE_MS) out.push({startMs: s, endMs: e});
      }
      return out;
    }

    function speechBits(merged, originMs, binMs, bitLength) {
      return bitSet(bitLength, set => {
        for (const span of merged) {
          const startBin = Math.trunc((span.startMs - originMs) / binMs);
          const endBin = Math.max(startBin + 1, Math.trunc((span.endMs - originMs + binMs - 1) / binMs));
          set(startBin, endBin);
        }
      });
    }

    function onsetBits(starts, originMs, binMs, radius, bitLength) {
      return bitSet(bitLength, set => {
        for (const start of starts) {
          const bin = Math.trunc((start - originMs) / binMs);
          set(bin - radius, bin + radius + 1);
        }
      });
    }

    // The precomputed fingerprint of one online subtitle file.
    function buildIndex(rawSpans) {
      const cleaned = cleanSpans(rawSpans);
      if (!cleaned.length) {
        const empty = bitSet(0, () => {});
        return {empty: true, merged: [], bursts: [], durationMs: 0, coarseSpeech: empty, coarseOnsets: empty,
          mediumSpeech: empty, mediumOnsets: empty};
      }
      const merged = mergeSpans(cleaned), bursts = burstStarts(cleaned);
      const durationMs = Math.min(merged[merged.length - 1].endMs, MAX_INDEXED_TIMELINE_MS);
      const coarseLength = Math.max(1, Math.floor((durationMs + COARSE_BIN_MS - 1) / COARSE_BIN_MS)) + 2;
      const mediumLength = Math.max(1, Math.floor((durationMs + MEDIUM_BIN_MS - 1) / MEDIUM_BIN_MS)) + 4;
      return {
        empty: false, merged, bursts, durationMs,
        coarseSpeech: speechBits(merged, 0, COARSE_BIN_MS, coarseLength),
        coarseOnsets: onsetBits(bursts, 0, COARSE_BIN_MS, 1, coarseLength),
        mediumSpeech: speechBits(merged, 0, MEDIUM_BIN_MS, mediumLength),
        mediumOnsets: onsetBits(bursts, 0, MEDIUM_BIN_MS, 3, mediumLength)
      };
    }

    function nearestSpanIndex(sorted, position) {
      let low = 0, high = sorted.length - 1;
      while (low < high) {
        const mid = (low + high) >>> 1;
        if (sorted[mid].endMs < position) low = mid + 1; else high = mid;
      }
      if (low > 0 && Math.abs(position - sorted[low - 1].endMs) < Math.abs(sorted[low].startMs - position)) return low - 1;
      return low;
    }

    function firstSpanEndingAfter(sorted, position) {
      let low = 0, high = sorted.length;
      while (low < high) {
        const mid = (low + high) >>> 1;
        if (sorted[mid].endMs <= position) low = mid + 1; else high = mid;
      }
      return low;
    }

    function nearestDistance(sorted, target) {
      let low = 0, high = sorted.length - 1;
      while (low <= high) {
        const mid = (low + high) >>> 1, value = sorted[mid];
        if (value === target) return 0;
        if (value < target) low = mid + 1; else high = mid - 1;
      }
      let best = Infinity;
      if (low < sorted.length) best = Math.min(best, Math.abs(sorted[low] - target));
      if (high >= 0) best = Math.min(best, Math.abs(sorted[high] - target));
      return best;
    }

    function selectLocalWindow(cleaned, position) {
      const primary = cleaned.filter(s => s.endMs >= position - LOCAL_WINDOW_BEFORE_MS && s.startMs <= position + LOCAL_WINDOW_AFTER_MS);
      let chosen = primary;
      if (primary.length < LOCAL_MIN_PREFERRED_CUES) {
        // The contiguous cluster nearest the playhead; a big seek gap is never bridged.
        const nearest = nearestSpanIndex(cleaned, position);
        let left = nearest, right = nearest;
        while (left > 0 && cleaned[left].startMs - cleaned[left - 1].endMs <= CLUSTER_BREAK_GAP_MS &&
          cleaned[right].endMs - cleaned[left - 1].startMs <= LOCAL_MAX_SPAN_MS &&
          position - cleaned[left - 1].startMs <= LOCAL_EXPANDED_RADIUS_MS) left--;
        while (right + 1 < cleaned.length && cleaned[right + 1].startMs - cleaned[right].endMs <= CLUSTER_BREAK_GAP_MS &&
          cleaned[right + 1].endMs - cleaned[left].startMs <= LOCAL_MAX_SPAN_MS &&
          cleaned[right + 1].startMs - position <= LOCAL_EXPANDED_RADIUS_MS) right++;
        chosen = cleaned.slice(left, right + 1);
      }
      if (chosen.length <= LOCAL_MAX_CUES) return chosen;
      const center = nearestSpanIndex(chosen, position);
      const start = Math.max(0, Math.min(chosen.length - LOCAL_MAX_CUES, center - LOCAL_MAX_CUES / 2));
      return chosen.slice(start, start + LOCAL_MAX_CUES);
    }

    function selectContiguousSpan(spans, position, maxCount) {
      if (spans.length <= maxCount) return spans;
      const center = nearestSpanIndex(spans, position);
      const start = Math.max(0, Math.min(spans.length - maxCount, center - Math.floor(maxCount / 2)));
      return spans.slice(start, start + maxCount);
    }

    // ------------------------------------------------------------ alignment

    // onlineMs(videoMs) = anchorOnlineMs + round((videoMs - fineTune - anchorVideoMs) * rate).
    function onlinePosition(alignment, playbackMs, fineTuneMs) {
      const adjusted = playbackMs - (fineTuneMs || 0);
      const mapped = alignment.anchorOnlineMs + (adjusted - alignment.anchorVideoMs) * alignment.rate;
      return Number.isFinite(mapped) ? Math.round(mapped) : playbackMs;
    }
    // Positive shows subtitles later than their timestamps.
    function effectiveDelayAt(alignment, videoMs) {
      return videoMs - onlinePosition(alignment, videoMs, 0);
    }

    function exactScore(referenceSpans, referenceBursts, online, lag) {
      const none = {lagMs: lag, speechDice: 0, combined: 0};
      if (!referenceSpans.length || !online.merged.length) return none;
      const onlineSpans = online.merged;
      const windowStart = Math.max(0, referenceSpans[0].startMs + lag);
      const windowEnd = Math.min(online.durationMs, referenceSpans[referenceSpans.length - 1].endMs + lag);
      if (windowEnd <= windowStart) return none;
      let refTotal = 0;
      for (const span of referenceSpans) {
        const s = Math.max(span.startMs + lag, windowStart), e = Math.min(span.endMs + lag, windowEnd);
        if (e > s) refTotal += e - s;
      }
      if (refTotal <= 0) return none;
      let onlineIndex = firstSpanEndingAfter(onlineSpans, windowStart);
      let onlineWindow = 0;
      for (let i = onlineIndex; i < onlineSpans.length && onlineSpans[i].startMs < windowEnd; i++) {
        const s = Math.max(onlineSpans[i].startMs, windowStart), e = Math.min(onlineSpans[i].endMs, windowEnd);
        if (e > s) onlineWindow += e - s;
      }
      const denominator = refTotal + onlineWindow;
      if (denominator <= 0) return none;
      let overlap = 0, refIndex = 0;
      while (refIndex < referenceSpans.length && onlineIndex < onlineSpans.length) {
        const rStart = referenceSpans[refIndex].startMs + lag, rEnd = referenceSpans[refIndex].endMs + lag;
        if (rEnd <= windowStart) { refIndex++; continue; }
        if (rStart >= windowEnd) break;
        const o = onlineSpans[onlineIndex];
        if (o.startMs >= windowEnd) break;
        const from = Math.max(rStart, o.startMs, windowStart), to = Math.min(rEnd, o.endMs, windowEnd);
        if (to > from) overlap += to - from;
        if (rEnd <= o.endMs) refIndex++; else onlineIndex++;
      }
      const speechDice = 2 * overlap / denominator;
      let onset = speechDice;
      if (referenceBursts.length && online.bursts.length) {
        let sum = 0, n = 0;
        for (const burst of referenceBursts) {
          const target = burst + lag;
          if (target < windowStart || target > windowEnd) continue;
          n++;
          const nearest = nearestDistance(online.bursts, target);
          if (nearest < 600) sum += 1 - nearest / 600;
        }
        if (n) onset = sum / n;
      }
      return {lagMs: lag, speechDice, combined: SPEECH_WEIGHT * speechDice + ONSET_WEIGHT * onset};
    }

    function insertPeak(peaks, lag, score) {
      if (peaks.length === MAX_COARSE_PEAKS && score <= peaks[peaks.length - 1].score) return;
      for (const existing of peaks) {
        if (Math.abs(existing.lag - lag) < DISTINCT_PEAK_SEPARATION_BINS && existing.score >= score) return;
      }
      for (let i = peaks.length - 1; i >= 0; i--) {
        if (Math.abs(peaks[i].lag - lag) < DISTINCT_PEAK_SEPARATION_BINS) peaks.splice(i, 1);
      }
      peaks.push({lag, score});
      peaks.sort((a, b) => b.score - a.score);
      if (peaks.length > MAX_COARSE_PEAKS) peaks.pop();
    }

    function dice(refSpeech, refOnsets, onlineSpeech, onlineOnsets, refOrigin, windowBins, lag, totalSpeech, minimum) {
      const start = refOrigin + lag, end = start + windowBins, bins = onlineSpeech.bitLength;
      const inside = start >= 0 && end <= bins;
      const clipStart = Math.max(0, -start), clipEnd = Math.min(windowBins, bins - start);
      const inBoundsSpeech = inside ? totalSpeech : refSpeech.countRange(clipStart, clipEnd);
      if (inBoundsSpeech < minimum) return -1;
      const speechDenominator = inBoundsSpeech + onlineSpeech.countRange(start, end);
      if (speechDenominator <= 0) return -1;
      const speechDice = 2 * refSpeech.andCount(onlineSpeech, start) / speechDenominator;
      const inBoundsOnsets = inside ? refOnsets.total : refOnsets.countRange(clipStart, clipEnd);
      const onsetDenominator = inBoundsOnsets + onlineOnsets.countRange(start, end);
      const onsetDice = onsetDenominator > 0 ? 2 * refOnsets.andCount(onlineOnsets, start) / onsetDenominator : speechDice;
      return SPEECH_WEIGHT * speechDice + ONSET_WEIGHT * onsetDice;
    }

    function searchCoarse(scaledWindow, online, maxOffsetMs) {
      const merged = mergeSpans(scaledWindow);
      if (!merged.length) return null;
      const bursts = burstStarts(scaledWindow);
      const refOrigin = Math.trunc(merged[0].startMs / COARSE_BIN_MS);
      const refOriginMs = refOrigin * COARSE_BIN_MS;
      const refEnd = Math.trunc((merged[merged.length - 1].endMs + COARSE_BIN_MS - 1) / COARSE_BIN_MS);
      const windowBins = Math.max(1, refEnd - refOrigin + 2);
      const refSpeech = speechBits(merged, refOriginMs, COARSE_BIN_MS, windowBins);
      const refOnsets = onsetBits(bursts, refOriginMs, COARSE_BIN_MS, 1, windowBins);
      const totalSpeech = refSpeech.total;
      if (totalSpeech < MIN_IN_BOUNDS_COARSE_BINS) return null;
      const maxLag = Math.trunc(Math.max(COARSE_BIN_MS, maxOffsetMs) / COARSE_BIN_MS);
      const onlineBins = online.coarseSpeech.bitLength;
      const lowest = Math.max(-maxLag, -refOrigin - windowBins), highest = Math.min(maxLag, onlineBins - refOrigin);
      if (lowest > highest) return null;
      const minimum = Math.max(MIN_IN_BOUNDS_COARSE_BINS, Math.trunc(totalSpeech * MIN_IN_BOUNDS_SPEECH_FRACTION));
      const peaks = [];
      let evaluated = 0, sum = 0, sumSq = 0;
      for (let lag = lowest; lag <= highest; lag++) {
        const score = dice(refSpeech, refOnsets, online.coarseSpeech, online.coarseOnsets, refOrigin, windowBins, lag, totalSpeech, minimum);
        if (score < 0) continue;
        evaluated++;
        sum += score;
        sumSq += score * score;
        insertPeak(peaks, lag, score);
      }
      if (evaluated < 10 || !peaks.length) return null;
      const mean = sum / evaluated;
      const deviation = Math.max(0.02, Math.sqrt(Math.max(0, sumSq / evaluated - mean * mean)));
      const second = peaks.length > 1 ? peaks[1].score : mean;
      return {peaks, second, z: (peaks[0].score - mean) / deviation};
    }

    function refineMedium(scaledMerged, scaledBursts, online, coarseLagMs) {
      const refOrigin = Math.trunc(scaledMerged[0].startMs / MEDIUM_BIN_MS);
      const refOriginMs = refOrigin * MEDIUM_BIN_MS;
      const refEnd = Math.trunc((scaledMerged[scaledMerged.length - 1].endMs + MEDIUM_BIN_MS - 1) / MEDIUM_BIN_MS);
      const windowBins = Math.max(1, refEnd - refOrigin + 4);
      const refSpeech = speechBits(scaledMerged, refOriginMs, MEDIUM_BIN_MS, windowBins);
      const refOnsets = onsetBits(scaledBursts, refOriginMs, MEDIUM_BIN_MS, 3, windowBins);
      if (refSpeech.total <= 0) return coarseLagMs;
      const center = Math.trunc(coarseLagMs / MEDIUM_BIN_MS);
      let bestLag = center, bestScore = -1;
      for (let lag = center - 12; lag <= center + 12; lag++) {   // ±600 ms
        const score = dice(refSpeech, refOnsets, online.mediumSpeech, online.mediumOnsets, refOrigin, windowBins, lag, refSpeech.total, 1);
        if (score > bestScore) { bestScore = score; bestLag = lag; }
      }
      return bestLag * MEDIUM_BIN_MS;
    }

    function refineFine(scaledMerged, scaledBursts, online, centerLag) {
      let best = exactScore(scaledMerged, scaledBursts, online, centerLag);
      for (let delta = -160; delta <= 160; delta += FINE_STEP_MS) {
        if (!delta) continue;
        const candidate = exactScore(scaledMerged, scaledBursts, online, centerLag + delta);
        if (candidate.combined > best.combined) best = candidate;
      }
      return best;
    }

    // Matched {alignment, speechDice, z}, {insufficient: n}, or {noMatch: true}.
    function align(referenceSpans, online, playbackMs, maxOffsetMs, corroboratedAudio = false) {
      const maxOffset = maxOffsetMs || MAX_SUBTITLE_DELAY_MS;
      if (!online || online.empty) return {noMatch: true};
      const cleaned = cleanSpans(referenceSpans);
      if (cleaned.length < MIN_ALIGNMENT_CUES) return {insufficient: cleaned.length, required: MIN_ALIGNMENT_CUES};
      const window = selectLocalWindow(cleaned, playbackMs);
      if (window.length < MIN_ALIGNMENT_CUES ||
          window[window.length - 1].endMs - window[0].startMs < MIN_ALIGNMENT_SPAN_MS) {
        return {insufficient: window.length, required: MIN_ALIGNMENT_CUES};
      }
      const anchorVideoMs = Math.max(window[0].startMs, Math.min(window[window.length - 1].endMs, playbackMs));
      const hasGlobal = cleaned[cleaned.length - 1].endMs - cleaned[0].startMs >= GLOBAL_DISAMBIGUATION_MIN_SPAN_MS && cleaned.length >= 24;
      const globalSpans = hasGlobal ? selectContiguousSpan(cleaned, playbackMs, 1500) : [];
      const candidates = [];
      for (const fps of corroboratedAudio ? [RATES[0]] : RATES) {
        const scaled = scaleSpans(window, fps.rate);
        const coarse = searchCoarse(scaled, online, maxOffset);
        if (!coarse) continue;
        const scaledMerged = mergeSpans(scaled), scaledBursts = burstStarts(scaled);
        let bestLag = 0, bestScore = -1, bestDice = 0;
        for (let i = 0; i < Math.min(REFINED_PEAKS_PER_RATE, coarse.peaks.length); i++) {
          const medium = refineMedium(scaledMerged, scaledBursts, online, coarse.peaks[i].lag * COARSE_BIN_MS);
          const fine = refineFine(scaledMerged, scaledBursts, online, medium);
          if (fine.combined > bestScore) { bestScore = fine.combined; bestDice = fine.speechDice; bestLag = fine.lagMs; }
        }
        if (bestScore < 0) continue;
        let globalDice = 0;
        if (hasGlobal) {
          const scaledGlobal = scaleSpans(globalSpans, fps.rate);
          globalDice = exactScore(mergeSpans(scaledGlobal), burstStarts(scaledGlobal), online, bestLag).speechDice;
        }
        candidates.push({fps, lag: bestLag, local: bestScore, localDice: bestDice, globalDice,
          coarseBest: coarse.peaks[0].score, second: coarse.second, z: coarse.z});
      }
      if (!candidates.length) return {noMatch: true};
      // A mid-episode cut lowers every rate's global fit; only use it when one rate fits cleanly.
      const useGlobal = hasGlobal && candidates.some(c => c.globalDice >= 0.55);
      let winner = null, winnerScore = -Infinity;
      for (const c of candidates) {
        const score = (useGlobal ? 0.5 * c.local + 0.5 * c.globalDice : c.local) - c.fps.prior;
        if (score > winnerScore) { winnerScore = score; winner = c; }
      }
      const margin = winner.coarseBest - winner.second;
      // Acoustic activity can split one subtitle into several bursts. A second, independent
      // scene must confirm its shift in matchTiming before we use this lower per-scene threshold.
      const requiredMargin = corroboratedAudio ? MIN_PEAK_MARGIN / 2 : MIN_PEAK_MARGIN;
      const confident = winner.localDice >= MIN_SPEECH_DICE && winner.z >= (corroboratedAudio ? 2.5 : MIN_Z_SCORE) &&
        (margin >= requiredMargin || (winner.localDice >= 0.68 && winner.z >= 5));
      if (!confident) return {noMatch: true};
      const anchorOnlineMs = Math.max(0, Math.round(anchorVideoMs * winner.fps.rate) + winner.lag);
      return {
        alignment: {anchorVideoMs, anchorOnlineMs, rate: winner.fps.rate, rateLabel: winner.fps.label, confidence: winner.localDice},
        speechDice: winner.localDice, z: winner.z, peakMargin: margin
      };
    }

    // A probe records two short stretches of dialogue from the same audio track. Match each
    // independently: a good fit to just one scene can be accidental (music, a recap or a cut).
    function matchTiming(reference, fileSpans) {
      const index = buildIndex(fileSpans);
      function supported(match, sample, minMargin) {
        if (!match.alignment || match.speechDice < 0.72 || match.peakMargin < minMargin) return false;
        const first = index.merged[0].startMs, last = index.durationMs;
        return sample.filter(span => onlinePosition(match.alignment, span.endMs) >= first &&
          onlinePosition(match.alignment, span.startMs) <= last).length >= 0.9 * sample.length;
      }
      if (reference.source === "embedded") {
        const result = align(reference.spans, index, reference.at);
        return supported(result, reference.spans, MIN_PEAK_MARGIN) ? result.alignment : null;
      }
      const spans = cleanSpans(reference.spans);
      const split = spans.findIndex((span, i) => i > 0 && span.startMs - spans[i - 1].endMs >= 60000);
      if (split < 5 || spans.length - split < 5) return null;
      const delays = [], scores = [];
      let clearestPeak = 0;
      for (const part of [spans.slice(0, split), spans.slice(split)]) {
        const at = part[Math.floor(part.length / 2)].startMs;
        const match = align(part, index, at, 120000, true);
        if (!supported(match, part, MIN_PEAK_MARGIN / 2)) return null;
        clearestPeak = Math.max(clearestPeak, match.peakMargin);
        delays.push(effectiveDelayAt(match.alignment, at));
        scores.push(match.speechDice);
      }
      if (clearestPeak < MIN_PEAK_MARGIN || Math.abs(delays[0] - delays[1]) > 400) return null;
      const estimate = Math.round((delays[0] + delays[1]) / 2);
      const delay = Math.abs(estimate) < 200 ? 0 : estimate;
      const anchor = spans[split].startMs;
      return {anchorVideoMs:anchor, anchorOnlineMs:anchor - delay, rate:1, rateLabel:"", confidence:Math.min(...scores)};
    }

    // A local stretch can fit both halves of a double episode, or a signs-only file. Before
    // replacing the viewer's choice, check the corrected file's coverage and subtitle quality.
    function matchAlternative(reference, cues, runtimeMs) {
      const match = matchTiming(reference, cueSpans(cues));
      if (!match || checkFile(cues).issue) return null;
      if (runtimeMs >= MIN_KNOWN_RUNTIME_MS) {
        const line = timeline(cues);
        line.lastCueEndMs = match.anchorVideoMs + (line.lastCueEndMs - match.anchorOnlineMs) / match.rate;
        if (!fitsRuntime(line, runtimeMs)) return null;
      }
      return match;
    }

    function evaluateAlignment(alignment, referenceSpans, online) {
      if (!referenceSpans.length || online.empty) return {lagMs: 0, speechDice: 0, combined: 0};
      const mapped = [];
      for (const cue of referenceSpans) {
        const start = onlinePosition(alignment, cue.startMs, 0), end = onlinePosition(alignment, cue.endMs, 0);
        if (end > start && end > 0) mapped.push({startMs: Math.max(0, start), endMs: end});
      }
      if (!mapped.length) return {lagMs: 0, speechDice: 0, combined: 0};
      return exactScore(mergeSpans(mapped), burstStarts(mapped), online, 0);
    }

    // Keeps a lock that still fits; replaces it only for a seek, a cut, real drift, or a clearer
    // long-span frame-rate match.
    function reconcile(current, referenceSpans, online, playbackMs, afterSeek, maxOffsetMs) {
      const cleaned = cleanSpans(referenceSpans);
      if (cleaned.length < MIN_ALIGNMENT_CUES || online.empty) return current;
      const near = cleaned.filter(s => s.endMs >= playbackMs - TRACKING_BEFORE_MS && s.startMs <= playbackMs + TRACKING_AFTER_MS);
      const evalWindow = near.length >= MIN_ALIGNMENT_CUES ? near : selectLocalWindow(cleaned, playbackMs);
      if (evalWindow.length < MIN_ALIGNMENT_CUES) return current;
      const currentScore = evaluateAlignment(current, evalWindow, online);
      const hasGlobal = cleaned[cleaned.length - 1].endMs - cleaned[0].startMs >= GLOBAL_DISAMBIGUATION_MIN_SPAN_MS && cleaned.length >= 24;
      if (!afterSeek && currentScore.speechDice >= 0.56 && (!hasGlobal || current.rate !== 1)) return current;
      const fresh = align(cleaned, online, playbackMs, maxOffsetMs);
      if (!fresh.alignment) return current;
      const freshScore = evaluateAlignment(fresh.alignment, evalWindow, online);
      const shift = Math.abs(effectiveDelayAt(fresh.alignment, playbackMs) - effectiveDelayAt(current, playbackMs));
      const rateChanged = Math.abs(fresh.alignment.rate - current.rate) > 1e-4;
      let replace = false;
      if (currentScore.speechDice < 0.42 && freshScore.speechDice >= 0.52) replace = true;
      else if (freshScore.combined - currentScore.combined >= 0.12 && shift >= 200) replace = true;
      else if (rateChanged && hasGlobal) {
        const span = selectContiguousSpan(cleaned, playbackMs, 1500);
        replace = evaluateAlignment(fresh.alignment, span, online).speechDice >= evaluateAlignment(current, span, online).speechDice + 0.08;
      } else if (!rateChanged && shift >= 220 && freshScore.combined - currentScore.combined >= 0.06) replace = true;
      return replace ? fresh.alignment : current;
    }
    // The same with the online index second, as the worker passes keyed indexes.
    function reconcileAt(current, online, referenceSpans, playbackMs, afterSeek) {
      return reconcile(current, referenceSpans, online, playbackMs, afterSeek);
    }

    // ------------------------------------------------------------ cue text

    // Sound descriptions, music, OpenSubtitles adverts: no speech, so not part of the rhythm.
    function isNonSpeech(text) {
      const raw = String(text || "");
      const lower = raw.toLowerCase();
      if (lower.includes("opensubtitles") || lower.includes("osdb.link")) return true;
      const kept = raw.replace(/\{\\[^}]*\}/g, "").replace(/<[^>]+>/g, "").split(/\r?\n/).filter(line => {
        const trimmed = line.trim();
        return trimmed && !/^\s*[♪♫#]+.*|.*[♪♫#]+\s*$/.test(trimmed);
      }).join("\n").replace(/\[[^\]]*\]|\([^)]*\)/g, "");
      return !/[\p{L}\p{N}]/u.test(kept);
    }

    // Cues {start, end, text} in seconds (the renderer's form) → dialogue spans in ms, leaving
    // out sound and music lines when enough dialogue remains.
    function cueSpans(cues) {
      const all = [], speech = [];
      for (const cue of cues || []) {
        const startMs = Math.round(Number(cue.start) * 1000), endMs = Math.round(Number(cue.end) * 1000);
        if (!(startMs >= 0) || !(endMs > startMs)) continue;
        const span = {startMs, endMs};
        all.push(span);
        if (!isNonSpeech(cue.text)) speech.push(span);
      }
      const chosen = speech.length >= MIN_ALIGNMENT_CUES && speech.length * 2 >= all.length ? speech : all;
      return chosen.sort((a, b) => a.startMs - b.startMs);
    }

    // Lines AVPlay showed ({startMs, endMs, text}), like capturedCuesToTimeSpans.
    function capturedSpans(cues) {
      const all = [], speech = [];
      for (const cue of cues || []) {
        const duration = cue.endMs - cue.startMs;
        if (!(cue.startMs >= 0) || !(duration >= MIN_ALIGNMENT_CUE_MS) || duration > MAX_ALIGNMENT_CUE_MS) continue;
        const span = {startMs: cue.startMs, endMs: cue.endMs};
        all.push(span);
        if (!isNonSpeech(cue.text)) speech.push(span);
      }
      return speech.length >= MIN_ALIGNMENT_CUES && speech.length * 2 >= all.length ? speech : all;
    }

    // Which recorded embedded tracks to align against: more dialogue near the playhead first,
    // forced or sign tracks last. tracks: [{id, label, cues:[{startMs, endMs, text}]}].
    function rankReferenceTracks(tracks, playbackMs) {
      return (tracks || []).map(track => {
        let local = 0, total = 0;
        for (const cue of track.cues || []) {
          const duration = cue.endMs - cue.startMs;
          if (duration < MIN_ALIGNMENT_CUE_MS || duration > MAX_ALIGNMENT_CUE_MS || isNonSpeech(cue.text)) continue;
          total++;
          if (cue.endMs >= playbackMs - LOCAL_WINDOW_BEFORE_MS && cue.startMs <= playbackMs + LOCAL_WINDOW_AFTER_MS) local++;
        }
        const label = String(track.label || "").toLowerCase();
        const forced = label.includes("forced") || label.includes("signs") || label.includes("commentary");
        return {track, local, total, forced};
      }).filter(r => r.total > 0).sort((a, b) => b.local - a.local || b.total - a.total || a.forced - b.forced).map(r => r.track);
    }

    // ------------------------------------------------------------ file to file (version follow)

    // The delay that puts `target` where `reference` plays with `referenceDelayMs`, when several
    // points of the title agree on one plain shift; null otherwise (another cut or frame rate).
    function alignedDelayMs(reference, referenceDelayMs, target, anchorMs) {
      const referenceSpans = [];
      for (const span of cueSpans(reference)) {
        const start = span.startMs + referenceDelayMs, end = span.endMs + referenceDelayMs;
        if (start >= 0 && end > start) referenceSpans.push({startMs: start, endMs: end});
      }
      if (referenceSpans.length < MIN_ALIGNMENT_CUES) return null;
      const index = buildIndex(cueSpans(target));
      if (index.empty) return null;
      const first = referenceSpans[0].startMs, last = referenceSpans[referenceSpans.length - 1].endMs;
      const anchors = [];
      if (Number.isFinite(anchorMs) && anchorMs >= first && anchorMs <= last) anchors.push(anchorMs);
      for (const at of [0.25, 0.5, 0.75]) {
        const value = first + Math.trunc((last - first) * at);
        if (!anchors.includes(value)) anchors.push(value);
      }
      const delays = [];
      for (const anchor of anchors) {
        const matched = align(referenceSpans, index, anchor);
        if (matched.alignment && matched.alignment.rate === 1) delays.push(effectiveDelayAt(matched.alignment, anchor));
      }
      let agreeing = [];
      for (const delay of delays) {
        const group = delays.filter(d => Math.abs(d - delay) <= ALIGNMENT_AGREEMENT_MS);
        if (group.length > agreeing.length) agreeing = group;
      }
      if (agreeing.length < 2 || agreeing.length * 2 < delays.length) return null;
      const delay = agreeing.slice().sort((a, b) => a - b)[agreeing.length >> 1];
      return Math.abs(delay) <= MAX_SUBTITLE_DELAY_MS ? delay : null;
    }

    // ------------------------------------------------------------ next-episode checks

    const MIN_SOURCE_CUES = 40;
    const MIN_CUES_PER_MINUTE = 2;
    const MIN_KNOWN_RUNTIME_MS = 3 * 60000;
    const CUE_START_TOLERANCE_MS = 300;
    const MAX_CUE_SHIFT_MS = 5000;
    const CUE_SHIFT_STEP_MS = 100;
    const MIN_CUE_START_AGREEMENT = 0.5;
    const MAX_LAST_LINE_DIFFERENCE_MS = 90000;

    // When each dialogue line starts and when the last ends; adverts never count.
    function timeline(cues) {
      const starts = [];
      let last = 0;
      for (const cue of cues || []) {
        const text = String(cue.text || "").toLowerCase();
        if (text.includes("opensubtitles") || text.includes("osdb.link")) continue;
        starts.push(Math.round(cue.start * 1000));
        last = Math.max(last, Math.round(cue.end * 1000));
      }
      return {starts: starts.sort((a, b) => a - b), lastCueEndMs: last};
    }

    // A full-dialogue file whose last line falls where this episode's dialogue can end.
    function fitsRuntime(line, runtimeMs) {
      const runtime = runtimeMs >= MIN_KNOWN_RUNTIME_MS ? runtimeMs : null;
      const minimum = Math.max(MIN_SOURCE_CUES, Math.trunc((runtime || 0) / 60000) * MIN_CUES_PER_MINUTE);
      if (line.starts.length < minimum) return false;
      if (runtime === null) return true;
      const overrun = Math.max(60000, Math.trunc(runtime / 50)), silence = Math.max(4 * 60000, Math.trunc(runtime * 7 / 100));
      return line.lastCueEndMs <= runtime + overrun && line.lastCueEndMs >= runtime - silence;
    }

    // Share of candidate starts within 300 ms of a reference start, after the best constant shift.
    function cueStartAgreement(candidate, reference) {
      if (!candidate.length || !reference.length) return 0;
      const sorted = reference.slice().sort((a, b) => a - b);
      function near(time) {
        let low = 0, high = sorted.length;
        while (low < high) { const mid = (low + high) >>> 1; if (sorted[mid] < time) low = mid + 1; else high = mid; }
        return (low < sorted.length && sorted[low] - time <= CUE_START_TOLERANCE_MS) ||
          (low > 0 && time - sorted[low - 1] <= CUE_START_TOLERANCE_MS);
      }
      let best = 0;
      for (let shift = -MAX_CUE_SHIFT_MS; shift <= MAX_CUE_SHIFT_MS; shift += CUE_SHIFT_STEP_MS) {
        let matches = 0;
        for (const time of candidate) if (near(time + shift)) matches++;
        if (matches > best) best = matches;
      }
      return best / candidate.length;
    }

    function matchesReference(candidate, reference, runtimeMs) {
      return fitsRuntime(candidate, runtimeMs) &&
        Math.abs(candidate.lastCueEndMs - reference.lastCueEndMs) <= MAX_LAST_LINE_DIFFERENCE_MS &&
        cueStartAgreement(candidate.starts, reference.starts) >= MIN_CUE_START_AGREEMENT;
    }

    // ------------------------------------------------------------ file check

    const MIN_OVERLAP_MS = 500, STUCK_LINE_MS = 30000, STUCK_MIN_COVERED = 3;
    const MIN_OVERLAPPING_LINES = 10, MIN_OVERLAPPING_PERCENT = 5, MAX_ACTIVE = 32;

    // The words alone: styling, punctuation, dashes and direction marks never make lines differ.
    function wordKey(text) {
      return String(text || "").replace(/<[^>]+>/g, "").toLowerCase().replace(/[^\p{L}\p{N}]+/gu, "");
    }

    const SCRIPTS = [[0x41, 0x24f, 1], [0x1e00, 0x1eff, 1], [0x370, 0x3ff, 2], [0x1f00, 0x1fff, 2], [0x400, 0x52f, 3],
      [0x590, 0x5ff, 4], [0xfb1d, 0xfb4f, 4], [0x600, 0x6ff, 5], [0x750, 0x77f, 5], [0x8a0, 0x8ff, 5], [0xfb50, 0xfdff, 5],
      [0xfe70, 0xfeff, 5], [0x900, 0xdff, 6], [0xe00, 0xe7f, 7], [0x1100, 0x11ff, 8], [0x3130, 0x318f, 8], [0xac00, 0xd7af, 8],
      [0x3040, 0x30ff, 9], [0x3400, 0x4dbf, 9], [0x4e00, 0x9fff, 9], [0xf900, 0xfaff, 9]];
    function scriptOf(code) {
      for (const [from, to, script] of SCRIPTS) if (code >= from && code <= to) return script;
      return 10;
    }
    // The writing system most of a line's first 48 letters use; 0 for a line without letters.
    function dominantScript(text) {
      const counts = new Array(11).fill(0);
      let letters = 0;
      for (const ch of String(text || "").replace(/<[^>]+>/g, "")) {
        if (!/\p{L}/u.test(ch)) continue;
        counts[scriptOf(ch.codePointAt(0))]++;
        if (++letters === 48) break;
      }
      let best = 0;
      for (let s = 1; s < 11; s++) if (counts[s] > counts[best]) best = s;
      return best;
    }

    // One pass in start order: lines shown over each other in the same place, and lines whose end
    // time is far too late. lines: [{start, end, text, top}] in seconds (the renderer's cues).
    function checkFile(cues, complete) {
      const lines = (cues || []).map(c => ({startMs: Math.round(c.start * 1000), endMs: Math.round(c.end * 1000), text: c.text,
        placement: c.top ? 1 : 0})).sort((a, b) => a.startMs - b.startMs);
      const overlapping = new Uint8Array(lines.length), keys = new Array(lines.length), scripts = new Int8Array(lines.length).fill(-1);
      let overlappingLines = 0, overlaps = 0, repeated = 0, twoScript = 0, firstOverlapMs = -1, stuck = null, stuckLines = 0;
      const key = i => keys[i] === undefined ? (keys[i] = wordKey(lines[i].text)) : keys[i];
      const script = i => scripts[i] < 0 ? (scripts[i] = dominantScript(lines[i].text)) : scripts[i];
      function close(index, covered) {
        const line = lines[index], duration = line.endMs - line.startMs;
        if (duration < STUCK_LINE_MS || covered < STUCK_MIN_COVERED) return;
        stuckLines++;
        if (!stuck || covered > stuck.coveredLines) stuck = {startMs: line.startMs, durationMs: duration, coveredLines: covered};
      }
      function count(earlier, later, startMs) {
        overlaps++;
        if (!overlapping[earlier]) { overlapping[earlier] = 1; overlappingLines++; }
        if (!overlapping[later]) { overlapping[later] = 1; overlappingLines++; }
        if (firstOverlapMs < 0) firstOverlapMs = startMs;
        if (key(earlier) === key(later)) repeated++;
        else {
          const a = script(earlier), b = script(later);
          if (a && b && a !== b) twoScript++;
        }
      }
      let active = [], covered = [];
      for (let index = 0; index < lines.length; index++) {
        const line = lines[index], start = line.startMs;
        const keptActive = [], keptCovered = [];
        for (let slot = 0; slot < active.length; slot++) {
          if (lines[active[slot]].endMs - start >= MIN_OVERLAP_MS) { keptActive.push(active[slot]); keptCovered.push(covered[slot]); }
          else close(active[slot], covered[slot]);
        }
        active = keptActive;
        covered = keptCovered;
        if (line.endMs - start < MIN_OVERLAP_MS) continue;
        const long = line.endMs - start >= STUCK_LINE_MS;
        let coveredByLine = 0;
        for (let slot = 0; slot < active.length; slot++) {
          const other = lines[active[slot]];
          if (other.placement !== line.placement) continue;
          const otherLong = other.endMs - other.startMs >= STUCK_LINE_MS;
          if (long || otherLong) {
            if (otherLong) covered[slot]++;
            if (long) coveredByLine++;
            continue;
          }
          count(active[slot], index, start);
        }
        if (active.length === MAX_ACTIVE) {
          let soonest = 0;
          for (let slot = 1; slot < active.length; slot++) if (lines[active[slot]].endMs < lines[active[soonest]].endMs) soonest = slot;
          close(active[soonest], covered[soonest]);
          active.splice(soonest, 1);
          covered.splice(soonest, 1);
        }
        active.push(index);
        covered.push(coveredByLine);
      }
      for (let slot = 0; slot < active.length; slot++) close(active[slot], covered[slot]);
      const flagged = overlappingLines >= MIN_OVERLAPPING_LINES && overlappingLines * 100 >= lines.length * MIN_OVERLAPPING_PERCENT;
      const issue = flagged && repeated * 2 >= overlaps ? "repeated_lines" :
        flagged && twoScript * 2 >= overlaps ? "two_languages" : flagged ? "overlapping_lines" : stuck ? "stuck_line" : null;
      return {issue, lineCount: lines.length, overlappingLines, overlaps, repeatedOverlaps: repeated, twoScriptOverlaps: twoScript,
        firstOverlapMs: firstOverlapMs >= 0 ? firstOverlapMs : null, stuckLine: stuck, stuckLines, complete: complete !== false};
    }

    return {bitSet, buildIndex, align, matchTiming, matchAlternative, reconcile, reconcileAt, evaluateAlignment, onlinePosition, effectiveDelayAt, cleanSpans,
      isNonSpeech, cueSpans, capturedSpans, rankReferenceTracks, alignedDelayMs, timeline, fitsRuntime, cueStartAgreement,
      matchesReference, checkFile, wordKey, dominantScript, RATES, MIN_ALIGNMENT_CUES, MAX_SUBTITLE_DELAY_MS};
  }

  const api = factory();

  // A Blob worker running the same factory: the aligner and file checks never block playback.
  // Indexes stay in the worker by key, so each file is sent once. Falls back to the main thread
  // (after a macrotask) where Worker or Blob URLs aren't available.
  api.worker = function (win) {
    const host = win || root;
    let worker = null, seq = 0;
    const pending = new Map();
    try {
      const source = "var A=(" + factory.toString() + ")(),I=new Map();onmessage=function(e){var d=e.data,r;try{" +
        "if(d.op==='index'){I.set(d.key,A.buildIndex(d.args[0]));r=true}" +
        "else if(d.op==='drop'){I.delete(d.key);r=true}" +
        "else{var x=I.get(d.key);if(d.key&&!x)throw new Error('no index');" +
        "r=A[d.op].apply(null,d.key?[d.args[0],x].concat(d.args.slice(1)):d.args)}" +
        "postMessage({id:d.id,result:r})}catch(err){postMessage({id:d.id,error:String(err&&err.message||err)})}}";
      const url = host.URL.createObjectURL(new host.Blob([source], {type: "text/javascript"}));
      try { worker = new host.Worker(url); } finally { host.URL.revokeObjectURL(url); }
      worker.onmessage = event => {
        const entry = pending.get(event.data.id);
        if (!entry) return;
        pending.delete(event.data.id);
        if (event.data.error) entry.reject(new Error(event.data.error)); else entry.resolve(event.data.result);
      };
      worker.onerror = () => { for (const entry of pending.values()) entry.reject(new Error("worker failed")); pending.clear(); worker = null; };
    } catch (_) { worker = null; }
    // Main-thread indexes for the fallback, rebuilt from the spans kept here when a worker that
    // held them crashed.
    const indexes = new Map(), sources = new Map();
    const later = fn => new Promise((resolve, reject) => (host.setTimeout || setTimeout)(() => {
      try { resolve(fn()); } catch (error) { reject(error); }
    }, 0));
    function call(op, key, args) {
      if (op === "index") sources.set(key, args[0]);
      if (op === "drop") sources.delete(key);
      if (!worker) {
        return later(() => {
          if (op === "index") { indexes.set(key, api.buildIndex(args[0])); return true; }
          if (op === "drop") { indexes.delete(key); return true; }
          if (key && !indexes.has(key) && sources.has(key)) indexes.set(key, api.buildIndex(sources.get(key)));
          const index = key ? indexes.get(key) : null;
          if (key && !index) throw new Error("no index");
          return api[op].apply(null, key ? [args[0], index].concat(args.slice(1)) : args);
        });
      }
      const id = ++seq;
      return new Promise((resolve, reject) => {
        pending.set(id, {resolve, reject});
        worker.postMessage({id, op, key, args});
      });
    }
    return {
      threaded: () => !!worker,
      index: (key, spans) => call("index", key, [spans]),
      drop: key => call("drop", key, []),
      align: (key, reference, playbackMs) => call("align", key, [reference, playbackMs]),
      reconcile: (key, current, reference, playbackMs, afterSeek) =>
        call("reconcileAt", key, [current, reference, playbackMs, afterSeek]),
      // Unkeyed helpers run with their own arguments.
      run: (op, ...args) => call(op, "", args),
      close() { if (worker) worker.terminate(); worker = null; for (const e of pending.values()) e.reject(new Error("closed")); pending.clear(); }
    };
  };

  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSubtitleAlign = api;
})(typeof window !== "undefined" ? window : globalThis);
