package de.ytab.youtube

import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray?.keywords(): List<String> {
    if (this == null) return emptyList()
    return (0 until length())
        .mapNotNull { (opt(it) as? String)?.trim()?.takeIf(String::isNotBlank) }
        .distinctBy { it.lowercase() }
}

private val keyword = Regex(""""([^"]+)"|[^\s"]+""")

internal fun channelKeywords(response: JSONObject, meta: JSONObject?): List<String> =
    response
        .path("microformat", "microformatDataRenderer")
        ?.optJSONArray("tags")
        .keywords()
        .ifEmpty {
            keyword
                .findAll(meta.str("keywords"))
                .map { it.value.trim('"').trim() }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .toList()
        }
