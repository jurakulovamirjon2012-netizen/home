package com.amirjon.smarthome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Backup web lookups that need no AI key, used only when Gemini's Google Search is unavailable:
 * Open-Meteo for the current weather and Wikipedia for facts. Both are public APIs.
 * Returns plain sentences with the source named, or null when nothing was found.
 */
class WebFallback {

    data class Answer(val text: String, val source: String)

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()

    suspend fun answer(query: String): Answer? = withContext(Dispatchers.IO) {
        try {
            if (SearchQuery.isWeather(query)) weather(query)?.let { return@withContext it }
            wikipedia(query)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun get(url: String): JSONObject? {
        val req = Request.Builder().url(url.toHttpUrl()).header("User-Agent", "UltronAssistant/1.0 (personal app)").build()
        http.newCall(req).execute().use { r -> return if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null }
    }

    private fun weather(query: String): Answer? {
        val place = SearchQuery.weatherPlace(query) ?: return null
        val geo = get("https://geocoding-api.open-meteo.com/v1/search".toHttpUrl().newBuilder().addQueryParameter("name", place).addQueryParameter("count", "1").build().toString())
            ?.optJSONArray("results")?.optJSONObject(0) ?: return null
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", geo.optDouble("latitude").toString())
            .addQueryParameter("longitude", geo.optDouble("longitude").toString())
            .addQueryParameter("current", "temperature_2m,weather_code,wind_speed_10m")
            .addQueryParameter("timezone", "auto").build().toString()
        val cur = get(url)?.optJSONObject("current") ?: return null
        val t = cur.optDouble("temperature_2m")
        if (t.isNaN()) return null
        val name = geo.optString("name").ifBlank { place }
        val wind = cur.optDouble("wind_speed_10m").takeIf { !it.isNaN() }
        val text = "Right now in $name it is ${Math.round(t)} degrees Celsius with ${SearchQuery.weatherText(cur.optInt("weather_code", -1))}" +
            (wind?.let { " and wind ${Math.round(it)} kilometres per hour" } ?: "") + "."
        return Answer(text, "Open-Meteo")
    }

    private fun wikipedia(query: String): Answer? {
        val lang = SearchQuery.wikiLang(query)
        val hit = get("https://$lang.wikipedia.org/w/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "query").addQueryParameter("list", "search").addQueryParameter("srsearch", query)
            .addQueryParameter("srlimit", "1").addQueryParameter("format", "json").addQueryParameter("utf8", "1").build().toString())
            ?.optJSONObject("query")?.optJSONArray("search")?.optJSONObject(0) ?: return null
        val title = hit.optString("title").ifBlank { return null }
        val sum = get("https://$lang.wikipedia.org/api/rest_v1/page/summary/".toHttpUrl().newBuilder().addPathSegment(title).build().toString())
        val extract = sum?.optString("extract").orEmpty()
        if (extract.isBlank()) return null
        return Answer(SearchQuery.shorten(extract), "Wikipedia")
    }
}
