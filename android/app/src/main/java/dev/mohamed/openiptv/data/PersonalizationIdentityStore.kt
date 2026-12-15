package dev.mohamed.openiptv.data

import android.content.Context
import java.util.UUID

/**
 * Owns the pseudonymous installation boundary used by personalization events. It deliberately
 * lives outside mutable user-facing settings and is never derived from a hardware identifier.
 */
class PersonalizationIdentityStore internal constructor(
    context: Context,
    preferenceName: String,
) {
    private val preferences = context.applicationContext
        .getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    val installationId: String
        get() = synchronized(INSTALLATION_ID_LOCK) {
            preferences.getString(INSTALLATION_ID_KEY, null)
                ?.takeIf(::isValidUuid)
                ?.let { return@synchronized it }
            val generated = UUID.randomUUID().toString()
            check(preferences.edit().putString(INSTALLATION_ID_KEY, generated).commit()) {
                "Unable to persist personalization installation identity"
            }
            generated
        }

    fun newSessionId(): String = UUID.randomUUID().toString()

    constructor(context: Context) : this(context, PREFERENCE_NAME)

    private fun isValidUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value.lowercase() }.getOrDefault(false)

    private companion object {
        val INSTALLATION_ID_LOCK = Any()
        const val PREFERENCE_NAME = "personalization_identity"
        const val INSTALLATION_ID_KEY = "installation_id"
    }
}
