package dev.mohamed.openiptv.data

import android.content.Context
import android.util.Base64
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.SortMode
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class AppSettings(
    val darkTheme: Boolean = true,
    val dynamicColors: Boolean = false,
    val autoPlayNextEpisode: Boolean = true,
    /** The player jumps past an episode's marked intro and recap once each, as playback reaches them. */
    val autoSkipIntroRecap: Boolean = false,
    val previewMode: PreviewMode = PreviewMode.WIFI_ONLY,
    /** The sort a library opens with until the viewer picks one there ([librarySorts]). */
    val defaultSort: SortMode = SortMode.PROVIDER_ORDER,
    /** The sort the viewer last chose in each library (Live TV, Movies, Series), kept across visits. */
    val librarySorts: Map<ContentType, SortMode> = emptyMap(),
    val bufferProfile: BufferProfile = BufferProfile.BALANCED,
    val subtitleSize: SubtitleSize = SubtitleSize.SYSTEM,
    val subtitleStyle: SubtitleStyle = SubtitleStyle.CLEAN,
    val subtitleLanguage: SubtitleLanguage = SubtitleLanguage.ENGLISH,
    /** Further languages the player offers one press away, after [subtitleLanguage]. */
    val subtitleExtraLanguages: List<SubtitleLanguage> = listOf(SubtitleLanguage.ENGLISH),
    val useExternalPlayer: Boolean = false,
    val adultContentHidden: Boolean = true,
    val epgOffsetMinutes: Int = 0,
    val recordingsFolderName: String = "Open IPTV",
    val diagnosticsEnabled: Boolean = false,
    val startupPreference: StartupScreenPreference = StartupScreenPreference.LAST_OPENED,
    val lastSelectedProviderId: Long? = null,
    val lastRootScreen: StartupScreen = StartupScreen.HOME,
    /** The Live TV collection the viewer last chose, e.g. "AR"; blank means all channels. */
    val liveCategoryPrefix: String = "",
    val liveCategoryPrefixProviderId: Long? = null,
    /** The Live TV country chosen for each provider, by its own id and its catalog's canonical id. */
    val liveCategoryPrefixes: Map<Long, String> = emptyMap(),
    /** A short prompt when a big match is about to start, while browsing. Reminders always prompt. */
    val bigMatchAlerts: Boolean = true,
    /** Sports events the household asked to be told about: event id to its start time (epoch ms). */
    val sportsReminders: Map<String, Long> = emptyMap(),
)

enum class StartupScreen(val label: String) {
    HOME("Home"),
    LIVE("Live TV"),
    GUIDE("Guide"),
    MOVIES("Movies"),
    SERIES("Series"),
    SEARCH("Search"),
    FAVORITES("Favorites"),
    RECORDINGS("Recordings"),
    PROVIDERS("Providers"),
    SETTINGS("Settings"),
}

enum class StartupScreenPreference(val label: String) {
    LAST_OPENED("Last opened"),
    HOME("Home"),
    LIVE("Live TV"),
    GUIDE("Guide"),
    MOVIES("Movies"),
    SERIES("Series"),
    SEARCH("Search"),
    FAVORITES("Favorites"),
    RECORDINGS("Recordings"),
    PROVIDERS("Providers"),
    SETTINGS("Settings"),
}

enum class PreviewMode(val label: String, val description: String) {
    OFF("Off", "Titles show their artwork only while you browse."),
    WIFI_ONLY("Wi-Fi / Ethernet", "A short clip plays when you stay on a title, on Wi-Fi or Ethernet only."),
    ALWAYS("Always", "A short clip plays when you stay on a title, on any connection."),
}

enum class SubtitleSize(val label: String, val scale: Float?) {
    SYSTEM("Device default", null),
    SMALL("Small", 0.8f),
    STANDARD("Standard", 1f),
    LARGE("Large", 1.25f),
    EXTRA_LARGE("Extra large", 1.5f),
}

enum class SubtitleStyle(val label: String, val description: String) {
    CLEAN("Clean", "White text with a soft shadow and no background box."),
    OUTLINE("Outline", "White text with a stronger black outline and no background box."),
    SOFT_BACKGROUND("Soft background", "White text on a translucent black background."),
    DEVICE("Device style", "Use the device caption colors, background, and embedded video styling."),
}

enum class SubtitleLanguage(val label: String, val apiCode: String) {
    ENGLISH("English", "en"),
    ARABIC("Arabic", "ar"),
    SPANISH("Spanish", "es"),
    FRENCH("French", "fr"),
    GERMAN("German", "de"),
    ITALIAN("Italian", "it"),
    PORTUGUESE("Portuguese", "pt"),
    TURKISH("Turkish", "tr"),
    PERSIAN("Persian", "fa"),
    RUSSIAN("Russian", "ru"),
    DUTCH("Dutch", "nl"),
    HINDI("Hindi", "hi"),
    URDU("Urdu", "ur"),
    INDONESIAN("Indonesian", "id"),
    CHINESE("Chinese", "zh-cn"),
    JAPANESE("Japanese", "ja"),
    KOREAN("Korean", "ko"),
    ALL("All languages", ""),
}

class SettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings

    fun update(transform: (AppSettings) -> AppSettings) {
        val value = transform(_settings.value)
        _settings.value = value
        val editor = preferences.edit()
            .putBoolean("darkTheme", value.darkTheme)
            .putBoolean("dynamicColors", value.dynamicColors)
            .putBoolean("autoPlayNextEpisode", value.autoPlayNextEpisode)
            .putBoolean("autoSkipIntroRecap", value.autoSkipIntroRecap)
            .putString("previewMode", value.previewMode.name)
            .putString("defaultSort", value.defaultSort.name)
            .putStringSet("librarySorts", encodeLibrarySorts(value.librarySorts))
            .putString("bufferProfile", value.bufferProfile.name)
            .putString("subtitleSize", value.subtitleSize.name)
            .putString("subtitleStyle", value.subtitleStyle.name)
            .putString("subtitleLanguage", value.subtitleLanguage.name)
            .putString("subtitleExtraLanguages", encodeSubtitleLanguages(value.subtitleExtraLanguages))
            .putBoolean("useExternalPlayer", value.useExternalPlayer)
            .putBoolean("adultContentHidden", value.adultContentHidden)
            .putInt("epgOffsetMinutes", value.epgOffsetMinutes)
            .putString("recordingsFolderName", value.recordingsFolderName)
            .putBoolean("diagnosticsEnabled", value.diagnosticsEnabled)
            .putString("startupPreference", value.startupPreference.name)
            .putString("lastRootScreen", value.lastRootScreen.name)
            .putString("liveCategoryPrefix", value.liveCategoryPrefix)
            .putStringSet("liveCategoryPrefixes", encodeLiveCategoryPrefixes(value.liveCategoryPrefixes))
            .putBoolean("bigMatchAlerts", value.bigMatchAlerts)
            .putStringSet("sportsReminders", encodeSportsReminders(value.sportsReminders))
        if (value.lastSelectedProviderId != null) {
            editor.putLong("lastSelectedProviderId", value.lastSelectedProviderId)
        } else {
            editor.remove("lastSelectedProviderId")
        }
        if (value.liveCategoryPrefixProviderId != null) {
            editor.putLong("liveCategoryPrefixProviderId", value.liveCategoryPrefixProviderId)
        } else {
            editor.remove("liveCategoryPrefixProviderId")
        }
        editor.apply()
    }

    fun hasParentalPin(): Boolean = preferences.contains("pinHash")

    fun setParentalPin(pin: String) {
        require(pin.length in 4..8 && pin.all(Char::isDigit)) { "PIN must contain 4–8 digits" }
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val saved = preferences.edit()
            .putString("pinSalt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("pinHash", Base64.encodeToString(pinHash(pin, salt), Base64.NO_WRAP))
            .commit()
        check(saved) { "Unable to save parental PIN" }
    }

    fun verifyParentalPin(pin: String): Boolean {
        val salt = preferences.getString("pinSalt", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return false
        val expected = preferences.getString("pinHash", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return false
        return MessageDigest.isEqual(expected, pinHash(pin, salt))
    }

    fun clearParentalPin() {
        val removed = preferences.edit().remove("pinSalt").remove("pinHash").commit()
        check(removed) { "Unable to remove parental PIN" }
    }

    private fun pinHash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun load(): AppSettings = AppSettings(
        darkTheme = preferences.getBoolean("darkTheme", true),
        dynamicColors = preferences.getBoolean("dynamicColors", false),
        autoPlayNextEpisode = preferences.getBoolean("autoPlayNextEpisode", true),
        autoSkipIntroRecap = preferences.getBoolean("autoSkipIntroRecap", false),
        previewMode = enumPreference("previewMode", PreviewMode.WIFI_ONLY),
        defaultSort = enumPreference("defaultSort", SortMode.PROVIDER_ORDER),
        librarySorts = decodeLibrarySorts(preferences.getStringSet("librarySorts", emptySet()).orEmpty()),
        bufferProfile = enumPreference("bufferProfile", BufferProfile.BALANCED),
        subtitleSize = enumPreference("subtitleSize", SubtitleSize.SYSTEM),
        subtitleStyle = enumPreference("subtitleStyle", SubtitleStyle.CLEAN),
        subtitleLanguage = enumPreference("subtitleLanguage", SubtitleLanguage.ENGLISH),
        subtitleExtraLanguages = preferences.getString("subtitleExtraLanguages", null)
            ?.let(::decodeSubtitleLanguages)
            ?: listOf(SubtitleLanguage.ENGLISH),
        useExternalPlayer = preferences.getBoolean("useExternalPlayer", false),
        adultContentHidden = preferences.getBoolean("adultContentHidden", true),
        epgOffsetMinutes = preferences.getInt("epgOffsetMinutes", 0),
        recordingsFolderName = preferences.getString("recordingsFolderName", "Open IPTV") ?: "Open IPTV",
        diagnosticsEnabled = preferences.getBoolean("diagnosticsEnabled", false),
        startupPreference = enumPreference("startupPreference", StartupScreenPreference.LAST_OPENED),
        lastSelectedProviderId = preferences.takeIf { it.contains("lastSelectedProviderId") }?.getLong("lastSelectedProviderId", 0L),
        lastRootScreen = enumPreference("lastRootScreen", StartupScreen.HOME),
        liveCategoryPrefix = preferences.getString("liveCategoryPrefix", "").orEmpty(),
        liveCategoryPrefixProviderId = preferences.takeIf { it.contains("liveCategoryPrefixProviderId") }
            ?.getLong("liveCategoryPrefixProviderId", 0L),
        liveCategoryPrefixes = decodeLiveCategoryPrefixes(preferences.getStringSet("liveCategoryPrefixes", emptySet()).orEmpty()),
        bigMatchAlerts = preferences.getBoolean("bigMatchAlerts", true),
        sportsReminders = decodeSportsReminders(preferences.getStringSet("sportsReminders", emptySet()).orEmpty()),
    )

    private inline fun <reified T : Enum<T>> enumPreference(key: String, fallback: T): T =
        preferences.getString(key, fallback.name)?.let { raw -> enumValues<T>().firstOrNull { it.name == raw } } ?: fallback
}

internal fun encodeSubtitleLanguages(languages: List<SubtitleLanguage>): String =
    languages.distinct().joinToString(",") { it.name }

internal fun decodeSubtitleLanguages(encoded: String): List<SubtitleLanguage> = encoded.split(',')
    .mapNotNull { name -> SubtitleLanguage.entries.firstOrNull { it.name == name.trim() } }
    .distinct()

/**
 * The languages the player offers as one-press choices: the preferred language first, then the
 * viewer's extra languages. "All languages" is a search scope, not something to read, so it is never one.
 */
internal fun AppSettings.quickSubtitleLanguages(): List<SubtitleLanguage> =
    (listOf(subtitleLanguage) + subtitleExtraLanguages)
        .filter { it != SubtitleLanguage.ALL }
        .distinct()
        .take(MAX_QUICK_SUBTITLE_LANGUAGES)

internal const val MAX_QUICK_SUBTITLE_LANGUAGES = 4

internal fun encodeLiveCategoryPrefixes(prefixes: Map<Long, String>): Set<String> =
    prefixes.filterValues(String::isNotBlank).mapTo(linkedSetOf()) { (providerId, prefix) -> "$providerId\t$prefix" }

/** The sort a library opens with: the one last chosen there, else [AppSettings.defaultSort]. */
internal fun AppSettings.librarySort(type: ContentType): SortMode = librarySorts[type] ?: defaultSort

internal fun encodeLibrarySorts(sorts: Map<ContentType, SortMode>): Set<String> =
    sorts.mapTo(linkedSetOf()) { (type, sort) -> "${type.name}=${sort.name}" }

internal fun decodeLibrarySorts(encoded: Set<String>): Map<ContentType, SortMode> = encoded.mapNotNull { entry ->
    val type = ContentType.entries.firstOrNull { it.name == entry.substringBefore('=') } ?: return@mapNotNull null
    val sort = SortMode.entries.firstOrNull { it.name == entry.substringAfter('=', "") } ?: return@mapNotNull null
    type to sort
}.toMap()

internal fun encodeSportsReminders(reminders: Map<String, Long>): Set<String> =
    reminders.filterKeys { it.isNotBlank() && '	' !in it }.mapTo(linkedSetOf()) { (eventId, startAt) -> "$eventId	$startAt" }

internal fun decodeSportsReminders(encoded: Set<String>): Map<String, Long> = encoded.mapNotNull { entry ->
    val eventId = entry.substringBefore('	', "")
    val startAt = entry.substringAfter('	', "").toLongOrNull() ?: return@mapNotNull null
    if (eventId.isBlank()) null else eventId to startAt
}.toMap()

/** Reminders for events that started more than [SPORTS_REMINDER_KEEP_MS] ago are dropped. */
internal fun Map<String, Long>.withoutStaleSportsReminders(now: Long): Map<String, Long> =
    filterValues { startAt -> startAt + SPORTS_REMINDER_KEEP_MS > now }

internal const val SPORTS_REMINDER_KEEP_MS = 6 * 3_600_000L

internal fun decodeLiveCategoryPrefixes(encoded: Set<String>): Map<Long, String> = encoded.mapNotNull { entry ->
    val providerId = entry.substringBefore('\t', "").toLongOrNull() ?: return@mapNotNull null
    val prefix = entry.substringAfter('\t', "")
    if (prefix.isBlank()) null else providerId to prefix
}.toMap()
