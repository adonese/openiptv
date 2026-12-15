package dev.mohamed.openiptv.core

import dev.mohamed.openiptv.domain.Program
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

class XmlTvParser(private val providerId: Long, private val offsetMinutes: Int = 0) {
    fun parse(input: InputStream, fromAt: Long = 0L, toAt: Long = Long.MAX_VALUE): List<Program> {
        val result = mutableListOf<Program>()
        parse(input, fromAt, toAt) { result += it }
        return result
    }

    fun parse(
        input: InputStream,
        fromAt: Long = 0L,
        toAt: Long = Long.MAX_VALUE,
        checkCancelled: () -> Unit = {},
        onProgram: (Program) -> Unit,
    ): Int {
        var count = 0
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        factory.newSAXParser().parse(input, object : DefaultHandler() {
            private var channel = ""
            private var start = 0L
            private var end = 0L
            private var title = ""
            private var description = ""
            private var icon = ""
            private var category = ""
            private var episode = ""
            private var rating = ""
            private var element = ""
            private val text = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                element = qName.lowercase()
                text.setLength(0)
                if (element == "programme") {
                    checkCancelled()
                    channel = attributes.getValue("channel").orEmpty()
                    start = parseDate(attributes.getValue("start").orEmpty())
                    end = parseDate(attributes.getValue("stop").orEmpty())
                    title = ""; description = ""; icon = ""; category = ""; episode = ""; rating = ""
                } else if (element == "icon") icon = attributes.getValue("src").orEmpty()
            }

            override fun characters(ch: CharArray, start: Int, length: Int) { text.append(ch, start, length) }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                val value = text.toString().trim()
                when (qName.lowercase()) {
                    "title" -> if (title.isBlank()) title = value
                    "desc" -> if (description.isBlank()) description = value
                    "category" -> if (category.isBlank()) category = value
                    "episode-num" -> if (episode.isBlank()) episode = value
                    "value" -> if (rating.isBlank()) rating = value
                    "programme" -> if (channel.isNotBlank() && title.isNotBlank() && end > fromAt && start < toAt) {
                        onProgram(Program(
                            id = "$providerId:${UUID.nameUUIDFromBytes("$channel|$start|$title".toByteArray())}",
                            providerId = providerId,
                            channelId = channel,
                            title = title,
                            description = description,
                            startAt = start + offsetMinutes * 60_000L,
                            endAt = end + offsetMinutes * 60_000L,
                            iconUrl = icon,
                            category = category,
                            episodeNumber = episode,
                            rating = rating,
                        ))
                        count++
                    }
                }
                element = ""
                text.setLength(0)
            }
        })
        return count
    }

    private fun parseDate(raw: String): Long {
        val value = raw.trim()
        val candidates = listOf("yyyyMMddHHmmss Z", "yyyyMMddHHmm Z", "yyyyMMddHHmmss", "yyyyMMddHHmm")
        for (pattern in candidates) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = true
                    if (!pattern.contains('Z')) timeZone = TimeZone.getTimeZone("UTC")
                }.parse(value)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }
}
