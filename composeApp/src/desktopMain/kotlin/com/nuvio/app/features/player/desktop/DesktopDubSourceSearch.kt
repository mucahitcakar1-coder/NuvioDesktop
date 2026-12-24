package com.nuvio.app.features.player.desktop

import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Desktop-side reader for the NuvioDub recipe document.
 *
 * The document is data, not executable code. Only the explicitly implemented operations below
 * are accepted. Unsupported recipes fail closed and do not return a guessed media URL.
 */
internal class DesktopDubSourceSearch(
    private val configUrl: String = DEFAULT_CONFIG_URL,
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
) {
    data class Request(
        val imdbId: String? = null,
        val title: String? = null,
        val year: Int? = null,
        val movie: Boolean = true,
        val season: Int? = null,
        val episode: Int? = null,
    )

    data class Hit(
        val url: String,
        val label: String,
        val language: String,
        val providerId: String,
        val headers: Map<String, String>,
        val delayMs: Int,
    )

    private data class Provider(
        val id: String, val label: String, val language: String, val base: String,
        val headers: Map<String, String>, val audioHeaders: Map<String, String>,
        val movieQueries: List<String>, val seriesQueries: List<String>, val searchUrl: String, val picks: List<Regex>,
        val steps: List<JsonObject>, val result: String, val delayMs: Int,
        val maxCandidates: Int,
    )

    fun find(request: Request): List<Hit> {
        val root = get(configUrl, emptyMap(), null).let(Json::parseToJsonElement).jsonObject
        if (root["schemaVersion"]?.jsonPrimitive?.intOrNull?.let { it > 1 } == true) return emptyList()
        if (root["autoSearch"]?.jsonPrimitive?.booleanOrNull == false) return emptyList()
        val providers = root["providers"]?.jsonArray.orEmpty().mapNotNull(::provider)
        val vars = linkedMapOf<String, String>()
        request.imdbId?.takeIf(String::isNotBlank)?.let { vars["imdb"] = it }
        request.title?.takeIf(String::isNotBlank)?.let {
            vars["title_raw"] = it
            vars["title"] = it.replace(Regex("""\s+\(\d{4}\)$"""), "").trim()
        }
        request.year?.let { vars["year"] = it.toString() }
        request.season?.let { vars["season"] = it.toString() }
        request.episode?.let { vars["episode"] = it.toString() }

        return providers.mapNotNull { p ->
            runCatching { findProvider(p, vars, request.movie) }.getOrNull()
        }.flatten().distinctBy { it.url }.take(2)
    }

    private fun provider(o: JsonElement): Provider? {
        return runCatching {
            val v = o.jsonObject
            if (v["enabled"]?.jsonPrimitive?.booleanOrNull == false) return@runCatching null
            val id = v.str("id").takeIf(String::isNotBlank) ?: return@runCatching null
            val base = v.str("base").trimEnd('/')
            if (!base.startsWith("https://")) return@runCatching null
            val search = v["search"]?.jsonObject ?: return@runCatching null
            val picks = search["pick"]?.strings().orEmpty().mapNotNull {
                runCatching { Regex(it, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)) }.getOrNull()
            }
            val steps = v["steps"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
            if (picks.isEmpty() || steps.isEmpty() || steps.size > 40) return@runCatching null
            Provider(
                id, v.str("label").ifBlank { "Türkçe Dublaj" }, v.str("lang").ifBlank { "tr" }, base,
                v["headers"]?.stringMap().orEmpty(), v["audioHeaders"]?.stringMap().orEmpty(),
                v["movie"]?.jsonObject?.get("queries")?.strings().orEmpty(),
                v["series"]?.jsonObject?.get("queries")?.strings().orEmpty(),
                search.str("url"), picks, steps, v.str("result"),
                v["audioDelayMs"]?.jsonPrimitive?.intOrNull?.coerceIn(-120_000, 120_000) ?: 0,
                search["maxCandidates"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 6) ?: 3,
            )
        }.getOrNull()
    }

