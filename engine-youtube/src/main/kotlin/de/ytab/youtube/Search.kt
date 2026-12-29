package de.ytab.youtube

import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException

enum class SearchDuration(internal val params: String?) {
    ANY(null),
    SHORT("EgIYBA%3D%3D"),
    MEDIUM("EgIYBQ%3D%3D"),
    LONG("EgIYAg%3D%3D"),
}

internal const val SUGGEST_HOST = "suggestqueries.google.com"

internal suspend fun Transport.suggestions(query: String): List<String> {
    val term = query.trim()
    if (term.length !in 1..256 || term.any { it.isISOControl() }) return emptyList()
    val locale = Locale.getDefault()
    val url =
        "https://$SUGGEST_HOST/complete/search"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("client", "firefox")
            .addQueryParameter("ds", "yt")
            .addQueryParameter("hl", locale.language.ifBlank { "en" })
            .addQueryParameter("gl", locale.country.ifBlank { "DE" })
            .addQueryParameter("oe", "utf-8")
            .addQueryParameter("q", term)
            .build()
    val request = Request.Builder().url(url).header("Cache-Control", "no-store").build()
    val reply =
        try {
            withTimeoutOrNull(2_000) { fetch(request, limit = 32 * 1024, attempts = 1) }
        } catch (_: IOException) {
            null
        } ?: return emptyList()
    val rows =
        try {
            JSONArray(reply.text).optJSONArray(1)
        } catch (_: JSONException) {
            null
        } ?: return emptyList()
    return buildList {
        for (i in 0 until rows.length()) {
            val text = (rows.opt(i) as? String)?.trim() ?: continue
            if (text.length !in 1..256 || text.any { it.isISOControl() }) continue
            if (none { it.equals(text, ignoreCase = true) }) add(text)
            if (size == 10) break
        }
    }
}

private val ageLabel =
    Regex(
        """(?<![\p{L}\d])(?:vor|il y a|hace) (\d{1,4}) (\p{L}+)(?!\p{L})""" +
            """|(?<![\p{L}\d])(\d{1,4}) (\p{L}+) (?:ago|назад)(?!\p{L})"""
    )

internal fun relativeAgeSeconds(label: String): Long? {
    val normalized = label.lowercase().replace('\u00a0', ' ').replace('\u202f', ' ')
    val match = ageLabel.find(normalized) ?: return null
    val count = (match.groups[1] ?: match.groups[3])?.value?.toLongOrNull() ?: return null
    val unit = (match.groups[2] ?: match.groups[4])?.value
    val seconds =
        when (unit) {
            "sekunde", "sekunden", "second", "seconds", "seconde", "secondes",
            "segundo", "segundos", "секунду", "секунды", "секунд" -> 1L
            "minute", "minuten", "minutes", "minuto", "minutos", "минуту", "минуты", "минут" -> 60L
            "stunde", "stunden", "hour", "hours", "heure", "heures", "hora", "horas",
            "час", "часа", "часов" -> 3_600L
            "tag", "tagen", "day", "days", "jour", "jours", "día", "días", "день", "дня", "дней" ->
                86_400L
            "woche", "wochen", "week", "weeks", "semaine", "semaines", "semana", "semanas",
            "неделю", "недели", "недель" -> 7 * 86_400L
            "monat", "monaten", "month", "months", "mois", "mes", "meses", "месяц", "месяца",
            "месяцев" -> 30 * 86_400L
            "jahr", "jahren", "year", "years", "an", "ans", "año", "años", "год", "года", "лет" ->
                365 * 86_400L
            else -> return null
        }
    return count * seconds
}
