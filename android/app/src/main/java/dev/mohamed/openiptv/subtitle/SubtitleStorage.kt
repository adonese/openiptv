package dev.mohamed.openiptv.subtitle

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONObject

internal class SubtitleCache(context: Context) {
    private val directory = File(context.applicationContext.filesDir, DIRECTORY_NAME)

    fun store(result: SubtitleSearchResult, payload: ByteArray, remoteFileName: String): SubtitleDownloadArtifact {
        val decoded = SubtitlePayloadDecoder.decode(payload, remoteFileName)
        val file = normalizedFile(
            stem = "opensubtitles-${result.fileId}",
            text = decoded.text,
            format = decoded.format,
        )
        return SubtitleDownloadArtifact(
            resultId = result.id,
            fileId = result.fileId,
            language = result.language,
            label = result.displayLabel,
            format = decoded.format,
            localFile = file,
            text = decoded.text,
        )
    }

    fun shifted(artifact: SubtitleDownloadArtifact, delayMs: Long): SubtitleDownloadArtifact {
        val normalizedDelay = normalizeSubtitleDelayMs(delayMs)
        if (normalizedDelay == 0L) return artifact.copy(delayMs = 0L)
        val shiftedText = SubtitleTimestampShifter.shift(artifact.text, artifact.format, normalizedDelay)
        val file = normalizedFile(
            stem = "opensubtitles-${artifact.fileId}-offset-$normalizedDelay",
            text = shiftedText,
            format = artifact.format,
        )
        return artifact.copy(localFile = file, text = shiftedText, delayMs = normalizedDelay)
    }

    fun restore(selection: SubtitleSelection): SubtitleDownloadArtifact? {
        val file = selection.localFile.takeIf(::isManagedFile)?.takeIf(File::isFile) ?: return null
        val bytes = file.inputStream().use { readBounded(it, SubtitlePayloadDecoder.MAX_NORMALIZED_BYTES) }
        val decoded = SubtitlePayloadDecoder.decode(bytes, file.name)
        return SubtitleDownloadArtifact(
            resultId = selection.resultId,
            fileId = selection.fileId,
            language = selection.language,
            label = selection.label,
            format = decoded.format,
            localFile = file,
            text = decoded.text,
            delayMs = selection.delayMs,
        )
    }

    /** A file this device already downloaded for [result], so choosing it again spends no download. */
    fun downloaded(result: SubtitleSearchResult): SubtitleDownloadArtifact? = runCatching {
        if (result.fileId <= 0L) return@runCatching null
        val name = Regex("opensubtitles-${result.fileId}-[0-9a-f]{16}\\.(srt|vtt)")
        val file = directory.listFiles { candidate -> candidate.isFile && name.matches(candidate.name) }
            ?.filter(::isManagedFile)
            ?.maxByOrNull(File::lastModified)
            ?: return@runCatching null
        val bytes = file.inputStream().use { readBounded(it, SubtitlePayloadDecoder.MAX_NORMALIZED_BYTES) }
        val decoded = SubtitlePayloadDecoder.decode(bytes, file.name)
        SubtitleDownloadArtifact(
            resultId = result.id,
            fileId = result.fileId,
            language = result.language,
            label = result.displayLabel,
            format = decoded.format,
            localFile = file,
            text = decoded.text,
        )
    }.getOrNull()

    /** Saves a catalog translation of the file [sourceFileId] as its own subtitle, never as the source. */
    fun storeTranslation(
        translationId: String,
        sourceFileId: Long,
        language: String,
        label: String,
        text: String,
    ): SubtitleDownloadArtifact {
        require(isValidSubtitleTranslationId(translationId)) { "Invalid subtitle translation id" }
        val decoded = SubtitlePayloadDecoder.decode(text.toByteArray(Charsets.UTF_8), "translation-$translationId.srt")
        if (decoded.format != SubtitleFormat.SRT) {
            throw SubtitleProviderException(SubtitleProviderErrorCode.UNSUPPORTED_FORMAT, "The translated subtitle is not SRT")
        }
        val file = normalizedFile(stem = "translation-$translationId", text = decoded.text, format = decoded.format)
        return translationArtifact(translationId, sourceFileId, language, label, file, decoded.text)
    }

    /** The translation this device already saved, so applying it again needs no download. */
    fun storedTranslation(
        translationId: String,
        sourceFileId: Long,
        language: String,
        label: String,
    ): SubtitleDownloadArtifact? = runCatching {
        if (!isValidSubtitleTranslationId(translationId)) return@runCatching null
        val name = Regex("translation-$translationId-[0-9a-f]{16}\\.srt")
        val file = directory.listFiles { candidate -> candidate.isFile && name.matches(candidate.name) }
            ?.filter(::isManagedFile)
            ?.maxByOrNull(File::lastModified)
            ?: return@runCatching null
        val bytes = file.inputStream().use { readBounded(it, SubtitlePayloadDecoder.MAX_NORMALIZED_BYTES) }
        val decoded = SubtitlePayloadDecoder.decode(bytes, file.name)
        translationArtifact(translationId, sourceFileId, language, label, file, decoded.text)
    }.getOrNull()

    /**
     * The subtitle's own timings, without the viewer's offset. Files written by older versions with
     * the offset baked in carry it in their name; current files keep it in the selection only.
     */
    fun originalText(artifact: SubtitleDownloadArtifact): String =
        if (artifact.delayMs != 0L && artifact.localFile.name.contains("-offset-")) {
            SubtitleTimestampShifter.shift(artifact.text, artifact.format, -artifact.delayMs)
        } else {
            artifact.text
        }

    private fun translationArtifact(
        translationId: String,
        sourceFileId: Long,
        language: String,
        label: String,
        file: File,
        text: String,
    ) = SubtitleDownloadArtifact(
        resultId = SUBTITLE_TRANSLATION_RESULT_PREFIX + translationId,
        fileId = sourceFileId,
        language = language,
        label = label,
        format = SubtitleFormat.SRT,
        localFile = file,
        text = text,
    )

    fun resolveManagedFile(fileName: String): File? {
        val cleanName = fileName.takeIf { it.isNotBlank() && it == File(it).name } ?: return null
        return File(directory, cleanName).takeIf(::isManagedFile)
    }

    fun isManagedFile(file: File): Boolean = runCatching {
        val root = directory.canonicalFile
        file.canonicalFile.parentFile == root
    }.getOrDefault(false)

    private fun normalizedFile(stem: String, text: String, format: SubtitleFormat): File {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        if (utf8.size > SubtitlePayloadDecoder.MAX_NORMALIZED_BYTES) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.DOWNLOAD_TOO_LARGE,
                "The normalized subtitle is larger than OpenIPTV's safety limit",
            )
        }
        ensureDirectory()
        val safeStem = stem.replace(unsafeFileNameCharacter, "-").trim('-').take(80).ifBlank { "subtitle" }
        val target = File(directory, "$safeStem-${sha256Hex(utf8).take(16)}.${format.extension}")
        if (target.isFile) return target
        val temporary = File.createTempFile("subtitle-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(utf8)
                output.fd.sync()
            }
            if (!temporary.renameTo(target) && !target.isFile) {
                throw SubtitleProviderException(
                    SubtitleProviderErrorCode.STORAGE,
                    "Unable to save the downloaded subtitle",
                )
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        return target
    }

    private fun ensureDirectory() {
        if ((!directory.isDirectory && !directory.mkdirs()) || !directory.isDirectory) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "Unable to create private subtitle storage",
            )
        }
    }

    private companion object {
        const val DIRECTORY_NAME = "subtitles"
        val unsafeFileNameCharacter = Regex("[^A-Za-z0-9._-]+")
    }
}

internal class SubtitleSelectionStore(context: Context, preferenceName: String = PREFERENCES_NAME) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
    private val cache = SubtitleCache(appContext)

    fun selection(
        mediaId: String,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleSelection? {
        if (mediaId.isBlank()) return null
        if (namespace.isBlank()) return null
        val raw = selectionJson(namespace, mediaId) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            if (root.optString("mediaId") != mediaId) return null
            val format = SubtitleFormat.valueOf(root.optString("format"))
            val localFile = cache.resolveManagedFile(root.optString("fileName")) ?: return null
            SubtitleSelection(
                mediaId = mediaId,
                resultId = root.optString("resultId").take(MAX_METADATA_LENGTH),
                fileId = root.optLong("fileId"),
                language = root.optString("language").take(MAX_METADATA_LENGTH),
                label = root.optString("label").take(MAX_LABEL_LENGTH),
                format = format,
                localFile = localFile,
                delayMs = normalizeSubtitleDelayMs(root.optLong("delayMs")),
            )
        }.getOrNull()
    }

    fun select(
        mediaId: String,
        artifact: SubtitleDownloadArtifact,
        delayMs: Long = artifact.delayMs,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleSelection {
        require(mediaId.isNotBlank()) { "A media id is required to select subtitles" }
        require(namespace.isNotBlank()) { "A subtitle preference namespace is required" }
        if (!cache.isManagedFile(artifact.localFile) || !artifact.localFile.isFile) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "The selected subtitle is outside OpenIPTV's private storage",
            )
        }
        val selection = SubtitleSelection(
            mediaId = mediaId,
            resultId = artifact.resultId.take(MAX_METADATA_LENGTH),
            fileId = artifact.fileId,
            language = artifact.language.take(MAX_METADATA_LENGTH),
            label = artifact.label.take(MAX_LABEL_LENGTH),
            format = artifact.format,
            localFile = artifact.localFile,
            delayMs = normalizeSubtitleDelayMs(delayMs),
        )
        write(selection, namespace)
        return selection
    }

    fun updateDelay(
        mediaId: String,
        delayMs: Long,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleSelection? {
        val updated = selection(mediaId, namespace)?.copy(delayMs = normalizeSubtitleDelayMs(delayMs)) ?: return null
        write(updated, namespace)
        return updated
    }

    fun clear(mediaId: String, namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE) {
        if (mediaId.isBlank()) return
        if (namespace.isBlank()) return
        if (!preferences.edit().remove(key(namespace, mediaId)).commit()) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "Unable to clear the saved subtitle selection",
            )
        }
    }

    private fun write(selection: SubtitleSelection, namespace: String) {
        val raw = JSONObject()
            .put("mediaId", selection.mediaId)
            .put("resultId", selection.resultId)
            .put("fileId", selection.fileId)
            .put("language", selection.language)
            .put("label", selection.label)
            .put("format", selection.format.name)
            .put("fileName", selection.localFile.name)
            .put("delayMs", selection.delayMs)
            .toString()
        if (!preferences.edit().putString(key(namespace, selection.mediaId), raw).commit()) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "Unable to save the subtitle selection",
            )
        }
    }

    private fun selectionJson(namespace: String, mediaId: String): String? {
        preferences.getString(key(namespace, mediaId), null)?.let { return it }
        if (namespace == DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE) return null
        return synchronized(LEGACY_MIGRATION_LOCK) {
            preferences.getString(key(namespace, mediaId), null)?.let { return@synchronized it }
            val migrationKey = legacyMigrationKey(mediaId)
            if (preferences.contains(migrationKey)) return@synchronized null
            val legacy = preferences.getString(legacyKey(mediaId), null) ?: return@synchronized null
            val migrated = preferences.edit()
                .putString(key(namespace, mediaId), legacy)
                .putString(migrationKey, namespace)
                .commit()
            legacy.takeIf { migrated }
        }
    }

    private fun key(namespace: String, mediaId: String): String =
        if (namespace == DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE) {
            legacyKey(mediaId)
        } else {
            "selection:${sha256Hex("$namespace\u0000$mediaId".toByteArray(Charsets.UTF_8))}"
        }

    private fun legacyKey(mediaId: String): String =
        "selection:${sha256Hex(mediaId.toByteArray(Charsets.UTF_8))}"

    private fun legacyMigrationKey(mediaId: String): String =
        "legacy-migrated:${sha256Hex(mediaId.toByteArray(Charsets.UTF_8))}"

    private companion object {
        const val PREFERENCES_NAME = "subtitle_selections"
        const val MAX_METADATA_LENGTH = 256
        const val MAX_LABEL_LENGTH = 512
        val LEGACY_MIGRATION_LOCK = Any()
    }
}

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
