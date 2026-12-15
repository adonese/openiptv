package dev.mohamed.openiptv.performance

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import dev.mohamed.openiptv.BuildConfig
import dev.mohamed.openiptv.core.M3uParser
import dev.mohamed.openiptv.core.XmlTvParser
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.ui.tvBrowseMediaItem
import java.io.ByteArrayInputStream
import java.io.File
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic CPU baseline only: no provider credentials, database, network, or main app. */
class PerformanceProbeActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = TextView(this).apply {
            textSize = 20f
            setPadding(32, 32, 32, 32)
            text = "Measuring synthetic IPTV CPU workloads…"
        }
        setContentView(status)
        Thread({
            if (intent.getBooleanExtra("export_report", false)) exportReport() else runProbe()
        }, "iptv-performance-probe").start()
    }

    /** Read-only recovery of a completed run; installing an updated probe with -r preserves it. */
    private fun exportReport() {
        try {
            updateStatus("Exporting the saved performance report…")
            val saved = File(filesDir, REPORT_FILE)
            check(saved.isFile) { "No saved performance report exists" }
            val bytes = saved.readBytes()
            // Base64 keeps pretty-printed JSON/newlines and every original byte intact in logcat.
            // Do not parse, modify, rewrite or regenerate the saved measurement report here.
            logChunks("REPORT_BYTES_CHUNK", Base64.encodeToString(bytes, Base64.NO_WRAP))
            Log.i(TAG, "EXPORT_COMPLETE bytes=${bytes.size}")
            updateStatus("Saved report exported: ${bytes.size} bytes.")
        } catch (failure: Throwable) {
            Log.e(TAG, "EXPORT_FAILED ${failure.javaClass.simpleName}: ${failure.message}", failure)
            updateStatus("Report export failed: ${failure.message}")
        }
    }

    private fun runProbe() {
        val warmups = intent.getIntExtra("warmups", 3).coerceIn(1, 20)
        val iterations = intent.getIntExtra("iterations", 7).coerceIn(3, 30)
        val caseFilter = intent.getStringExtra("case_prefix").orEmpty()
        val results = JSONArray()
        val report = JSONObject().apply {
            put("schema_version", 1)
            put("application_id", BuildConfig.APPLICATION_ID)
            put("version", BuildConfig.VERSION_NAME)
            put("build_type", BuildConfig.BUILD_TYPE)
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("sdk", Build.VERSION.SDK_INT)
            put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            put("available_processors", Runtime.getRuntime().availableProcessors())
            put("started_at_ms", System.currentTimeMillis())
            put("warmups", warmups)
            put("iterations", iterations)
            put("fixtures", "synthetic; prepared outside timed regions; no network or database")
            put("timing", "one complete batch per sample; elapsed realtime and benchmark thread CPU")
            put("runtime_counters", "ART process-wide counters; null when unsupported; may include idle activity allocations")
            put("status", "running")
            put("results", results)
        }
        Log.i(TAG, "HEADER $report")
        try {
            if (caseFilter.startsWith("comparison")) {
                val comparison = NativeComparisonProbe(warmups, iterations, caseFilter)
                report.put("schema_version", 2)
                report.put("baseline_source_revision", "4be867c")
                report.put("native_parity", comparison.verifyParserParity())
                report.put("timing", "complete retained batches; checksum and full equality outside timing; cold cache construction included")
                report.put("sample_order", "variant order rotates each round within each workload/cache-state group; GC before every timed sample")
                report.put("counter_limitation", "ART counters measure Java allocations only; native temporary allocation/RSS is not measured")
                comparison.run(::updateStatus) { result ->
                    results.put(result)
                    Log.i(TAG, "CASE $result")
                    writeReport(report)
                }
                check(results.length() > 0) { "No cases match '$caseFilter'" }
            } else {
                val cases = buildCases().filter { it.name.startsWith(caseFilter) }
                check(cases.isNotEmpty()) { "No cases match '$caseFilter'" }
                cases.forEachIndexed { index, case ->
                    updateStatus("${index + 1}/${cases.size}: ${case.name}")
                    val expectedOutcome = case.run()
                    validate(case, expectedOutcome)
                    repeat(warmups - 1) { validate(case, case.run(), expectedOutcome) }
                    // GC outside timing reduces interference from fixtures/previous workloads.
                    // Allocations and GC caused by the workload itself remain inside each sample.
                    Runtime.getRuntime().gc()
                    val samples = (0 until iterations).map {
                        val before = runtimeCounters()
                        val cpuStart = Debug.threadCpuTimeNanos()
                        val elapsedStart = SystemClock.elapsedRealtimeNanos()
                        val outcome = case.run()
                        val elapsedNs = SystemClock.elapsedRealtimeNanos() - elapsedStart
                        val cpuNs = Debug.threadCpuTimeNanos() - cpuStart
                        val after = runtimeCounters()
                        validate(case, outcome, expectedOutcome)
                        JSONObject().apply {
                            put("elapsed_ns", elapsedNs)
                            put("thread_cpu_ns", cpuNs)
                            put("rows", outcome.rows)
                            put("checksum", outcome.checksum)
                            COUNTERS.forEach { counter ->
                                val delta = before[counter]?.let { start -> after[counter]?.minus(start) }
                                put(counter, delta ?: JSONObject.NULL)
                            }
                        }
                    }
                    val result = JSONObject().apply {
                        put("case", case.name)
                        put("input_rows", case.inputRows)
                        put("expected_output_rows", case.expectedRows)
                        put("description", case.description)
                        put("samples", JSONArray(samples))
                        put("elapsed_ms", summarize(samples.map { it.getLong("elapsed_ns") }))
                        put("thread_cpu_ms", summarize(samples.map { it.getLong("thread_cpu_ns") }))
                    }
                    results.put(result)
                    Log.i(TAG, "CASE ${result}")
                    writeReport(report)
                }
            }
            report.put("completed_at_ms", System.currentTimeMillis())
            report.put("status", "complete")
            writeReport(report)
            logReport(report)
            Log.i(TAG, "COMPLETE ${results.length()} cases; completed_at_ms=${report.getLong("completed_at_ms")}; status=complete; checksum=$blackhole")
            updateStatus("Complete: ${results.length()} cases.\nReport: $REPORT_FILE")
        } catch (failure: Throwable) {
            report.put("status", "failed")
            report.put("error", "${failure.javaClass.simpleName}: ${failure.message}")
            writeReport(report)
            logReport(report)
            Log.e(TAG, "FAILED", failure)
            updateStatus("Measurement failed: ${failure.message}")
        }
    }

    private fun writeReport(report: JSONObject) {
        val json = report.toString(2)
        File(filesDir, REPORT_FILE).writeText(json)
        // Optional file export; some Android versions deny adb shell access to this directory.
        getExternalFilesDir(null)?.let { File(it, REPORT_FILE).writeText(json) }
    }

    private fun logReport(report: JSONObject) {
        // Authoritative export for non-debuggable APKs, including Android versions whose
        // scoped storage prevents adb shell from reading externalFilesDir. Compact JSON
        // and small chunks avoid logcat's per-entry byte limit, including Unicode devices.
        logChunks("REPORT_CHUNK", report.toString())
    }

    private fun logChunks(prefix: String, value: String) {
        val chunks = value.chunked(1_000)
        chunks.forEachIndexed { index, chunk ->
            Log.i(TAG, "$prefix ${index + 1}/${chunks.size} $chunk")
            // Fire OS drops sustained log bursts. This is export-only work after every timer.
            SystemClock.sleep(20)
        }
    }

    private fun updateStatus(text: String) = runOnUiThread { status.text = text }

    private fun validate(case: ProbeCase, outcome: Outcome, expected: Outcome? = null) {
        check(outcome.rows == case.expectedRows) {
            "${case.name}: expected ${case.expectedRows}, got ${outcome.rows}"
        }
        check(expected == null || outcome.checksum == expected.checksum) {
            "${case.name}: output checksum changed between iterations"
        }
        blackhole = blackhole xor outcome.checksum
    }

    private fun runtimeCounters(): Map<String, Long?> = COUNTERS.associateWith { key ->
        runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull()
    }

    private fun summarize(values: List<Long>): JSONObject {
        val sorted = values.sorted()
        return JSONObject().apply {
            put("min", sorted.first() / 1_000_000.0)
            put("median", sorted[sorted.size / 2] / 1_000_000.0)
            put("p90", sorted[kotlin.math.ceil(sorted.size * 0.9).toInt() - 1] / 1_000_000.0)
            put("max", sorted.last() / 1_000_000.0)
        }
    }

    private fun buildCases(): List<ProbeCase> = buildList {
        for (size in listOf(60, 500, 5_000)) {
            for (structured in listOf(false, true)) {
                val entries = metadataFixture(size, structured)
                val source = if (structured) "structured" else "raw"
                add(ProbeCase("metadata.presentation.$source.$size", size, size,
                    "One actual mediaPresentation() call per entry; retained batch; 1/3 LIVE, 2/3 SERIES") {
                    var checksum = 0L
                    val presentations = entries.map { entry ->
                        val presentation = entry.mediaPresentation()
                        check(presentation.displayTitle.isNotBlank())
                        checksum += presentation.displayTitle.hashCode() + presentation.tags.size.toLong()
                        presentation
                    }
                    outputSink = presentations
                    Outcome(entries.size, checksum)
                })
                add(ProbeCase("metadata.tv_cards.$source.$size", size, size,
                    "Actual tvBrowseMediaItem(); retained batch; repeated presentation/subtitle/quality logic; 1/3 LIVE, 2/3 SERIES") {
                    var checksum = 0L
                    val cards = entries.map { entry ->
                        val card = tvBrowseMediaItem("series", "synthetic", entry, emptyList(), FIXTURE_TIME_MS)
                        check(card.displayTitle.isNotBlank())
                        checksum += card.displayTitle.hashCode() + card.metadata.hashCode().toLong()
                        card
                    }
                    outputSink = cards
                    Outcome(entries.size, checksum)
                })
            }
        }
        for (size in listOf(1_000, 10_000)) {
            val playlist = m3uFixture(size)
            add(ProbeCase("m3u.streaming.$size", size, size,
                "Actual parseStreaming(); callbacks collect complete categories/media into lists; excludes database persistence") {
                var checksum = 0L
                val categories = ArrayList<Category>(20)
                val media = ArrayList<MediaEntry>(size)
                val summary = M3uParser().parseStreaming(
                    providerId = 1L,
                    reader = StringReader(playlist),
                    onCategory = {
                        categories.add(it)
                        checksum += it.name.hashCode()
                    },
                    onMedia = {
                        media.add(it)
                        checksum += it.name.hashCode() + it.id.hashCode().toLong()
                    },
                )
                check(summary.categoryCount == 20)
                check(media.size == summary.mediaCount && categories.size == summary.categoryCount)
                outputSink = categories to media
                Outcome(summary.mediaCount, checksum)
            })
            val guide = xmlTvFixture(size)
            for (excluded in listOf(false, true)) {
                val window = if (excluded) "excluded_window" else "full_window"
                add(ProbeCase("xmltv.streaming.$window.$size", size, if (excluded) 0 else size,
                    "Actual SAX parse(); callbacks collect complete programmes into a list; excludes persistence; ${if (excluded) "all rows filtered out" else "all rows retained"}") {
                    var checksum = 0L
                    val programmes = ArrayList<Program>(if (excluded) 0 else size)
                    val count = XmlTvParser(1L).parse(
                        input = ByteArrayInputStream(guide),
                        fromAt = if (excluded) FIXTURE_TIME_MS + 172_800_000L else 0L,
                        toAt = Long.MAX_VALUE,
                        onProgram = {
                            programmes.add(it)
                            checksum += it.title.hashCode() + it.startAt
                        },
                    )
                    check(programmes.size == count)
                    outputSink = programmes
                    Outcome(count, checksum)
                })
            }
        }
    }

    private fun metadataFixture(size: Int, structured: Boolean): List<MediaEntry> = List(size) { index ->
        val title = "Synthetic Title $index"
        val decorated = when (index % 6) {
            0 -> "AR | NF | FHD | SUBS - $title (2025) (US)"
            1 -> "VIP: $title HD"
            2 -> "EN: ${index % 100}. $title 2160P (2024) (UK)"
            3 -> "ᴴᴰ - $title (2026) ●"
            4 -> "مسلسل تجريبي $index (2025)"
            else -> title
        }
        MediaEntry(
            id = "synthetic:$index",
            providerId = 1L,
            remoteId = "$index",
            type = if (index % 3 == 0) ContentType.LIVE else ContentType.SERIES,
            name = decorated,
            genre = "Drama, Mystery",
            rating = 8.2,
            metadata = if (structured) mapOf(
                "presentation:display_title" to title,
                "presentation:canonical_title" to title,
                "presentation:tags" to "LANGUAGE:EN,QUALITY:FHD,SERVICE:NF",
                "presentation:year" to "2025",
                "presentation:country" to "US",
                "presentation:confidence" to "0.99",
                "presentation:provenance" to "synthetic_backend",
                "presentation:parser_version" to "synthetic-v1",
            ) else emptyMap(),
        )
    }

    private fun m3uFixture(size: Int): String = buildString(size * 300) {
        append("#EXTM3U url-tvg=\"https://example.invalid/guide.xml\"\n")
        repeat(size) { index ->
            append("#EXTINF:-1 tvg-id=\"channel-$index\" tvg-name=\"Synthetic Channel $index\" ")
            append("tvg-logo=\"https://example.invalid/art/$index.png\" group-title=\"Group ${index % 20}\" ")
            append("catchup=\"append\" catchup-days=\"3\" tvg-chno=\"${index + 1}\",Synthetic Channel $index\n")
            if (index % 5 == 0) append("#EXTVLCOPT:http-user-agent=SyntheticPlayer\n")
            append("https://example.invalid/live/$index.m3u8\n")
        }
    }

    private fun xmlTvFixture(size: Int): ByteArray {
        val formatter = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val start = formatter.format(Date(FIXTURE_TIME_MS))
        val stop = formatter.format(Date(FIXTURE_TIME_MS + 3_600_000L))
        return buildString(size * 350) {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv>\n")
            repeat(size) { index ->
                append("<programme channel=\"channel-${index % 200}\" start=\"$start\" stop=\"$stop\">")
                append("<title lang=\"en\">Synthetic Programme $index</title>")
                append("<desc>Representative synthetic description &amp; schedule details $index.</desc>")
                append("<category>Drama</category><episode-num system=\"xmltv_ns\">0.1.</episode-num>")
                append("<icon src=\"https://example.invalid/art/$index.png\"/><rating><value>PG</value></rating>")
                append("</programme>\n")
            }
            append("</tv>")
        }.toByteArray(Charsets.UTF_8)
    }

    private data class Outcome(val rows: Int, val checksum: Long)
    private data class ProbeCase(
        val name: String,
        val inputRows: Int,
        val expectedRows: Int,
        val description: String,
        val run: () -> Outcome,
    )

    private companion object {
        const val TAG = "OpenIptvPerfProbe"
        const val REPORT_FILE = "performance-probe.json"
        const val FIXTURE_TIME_MS = 1_790_380_800_000L // Fixed synthetic schedule, independent of wall clock.
        val COUNTERS = listOf(
            "art.gc.bytes-allocated",
            "art.gc.gc-count",
            "art.gc.gc-time",
            "art.gc.blocking-gc-count",
            "art.gc.blocking-gc-time",
        )
        @Volatile var blackhole = 0L
        // Escape complete output batches to prevent release R8 from removing unobserved fields.
        @Volatile var outputSink: Any? = null
    }
}
