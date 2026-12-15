package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.domain.ContentType
import java.net.URLEncoder
import org.json.JSONObject

internal data class SearchSuggestion(val query: String, val mediaId: String, val title: String, val type: ContentType)
internal data class RecentSearch(val query: String, val type: ContentType?, val searchedAt: String)
internal data class SearchAssistance(val suggestions: List<SearchSuggestion> = emptyList(), val recentSearches: List<RecentSearch> = emptyList())

/** Account transport owns bearer access and rejects a response crossing an account boundary. */
internal class AccountSearchClient(
    private val access: AccountCatalogAccess,
    baseUrl: String,
    private val namespace: String,
) {
    private val base = baseUrl.trimEnd('/') + "/v1/me/search"
    suspend fun suggestions(query: String, type: ContentType?): SearchAssistance {
        val response = try {
            access.get("$base/suggestions?q=${encode(query)}&limit=8" + typeParam(type), expectedNamespace = namespace)
        } catch (error: AccountCatalogHttpException) {
            if (error.statusCode == 404) return SearchAssistance()
            throw error
        } ?: return SearchAssistance()
        if (response.statusCode == 404) return SearchAssistance()
        check(response.statusCode in 200..299) { "Search suggestions unavailable" }
        val json = JSONObject(response.body)
        val suggestions = json.optJSONArray("suggestions")
        val history = json.optJSONArray("recent_searches")
        return SearchAssistance(
            suggestions = (0 until minOf(suggestions?.length() ?: 0, 8)).mapNotNull { index ->
                val item = suggestions?.optJSONObject(index) ?: return@mapNotNull null
                val contentType = parseType(item.optString("type")) ?: return@mapNotNull null
                val text = item.optString("query").takeIf(String::isNotBlank) ?: return@mapNotNull null
                SearchSuggestion(text, item.optString("media_id"), item.optString("title", text), contentType)
            },
            recentSearches = (0 until minOf(history?.length() ?: 0, 20)).mapNotNull { index ->
                val item = history?.optJSONObject(index) ?: return@mapNotNull null
                val text = item.optString("query").takeIf(String::isNotBlank) ?: return@mapNotNull null
                RecentSearch(text, parseType(item.optString("type")), item.optString("searched_at"))
            },
        )
    }

    suspend fun record(query: String, type: ContentType?) {
        if (query.isBlank()) return
        val body = JSONObject().put("query", query)
        supportedType(type)?.let { body.put("type", it.name) }
        access.sendJson("$base/history", "POST", body.toString(), expectedNamespace = namespace)
    }

    suspend fun remove(recent: RecentSearch?) {
        val suffix = recent?.let { "?q=${encode(it.query)}&type=${encode(supportedType(it.type)?.name.orEmpty())}" }.orEmpty()
        access.sendJson("$base/history$suffix", "DELETE", "{}", expectedNamespace = namespace)
    }

    private fun typeParam(type: ContentType?) = supportedType(type)?.let { "&type=${it.name}" }.orEmpty()
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun parseType(value: String) = ContentType.entries.firstOrNull { it.name == value && it != ContentType.EPISODE }
    private fun supportedType(type: ContentType?) = type?.takeUnless { it == ContentType.EPISODE }
}
