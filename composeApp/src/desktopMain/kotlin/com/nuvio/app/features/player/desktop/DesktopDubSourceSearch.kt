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
        val queries: List<String>, val searchUrl: String, val picks: List<Regex>,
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
            runCatching { findProvider(p, vars) }.getOrNull()
        }.flatten().distinctBy { it.url }.take(2)
    }

    private fun provider(o: JsonElement): Provider? = runCatching {
        val v = o.jsonObject
        if (v["enabled"]?.jsonPrimitive?.booleanOrNull == false) return null
        val id = v.str("id").takeIf(String::isNotBlank) ?: return null
        val base = v.str("base").trimEnd('/')
        if (!base.startsWith("https://")) return null
        val search = v["search"]?.jsonObject ?: return null
        val picks = search["pick"]?.strings().orEmpty().mapNotNull { runCatching { Regex(it, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)) }.getOrNull() }
        val steps = v["steps"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
        if (picks.isEmpty() || steps.isEmpty() || steps.size > 40) return null
        Provider(
            id, v.str("label").ifBlank { "Türkçe Dublaj" }, v.str("lang").ifBlank { "tr" }, base,
            v["headers"]?.stringMap().orEmpty(), v["audioHeaders"]?.stringMap().orEmpty(),
            v[if (v["movie"] != null) "movie" else "series"]?.jsonObject?.get("queries")?.strings().orEmpty(),
            search.str("url"), picks, steps, v.str("result"),
            v["audioDelayMs"]?.jsonPrimitive?.intOrNull?.coerceIn(-120_000, 120_000) ?: 0,
            search["maxCandidates"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 6) ?: 3,
        )
    }.getOrNull()

    private fun findProvider(p: Provider, original: Map<String, String>): List<Hit> {
        val vars = original.toMutableMap().apply { put("base", p.base) }
        val hits = mutableListOf<Hit>()
        for (queryTemplate in p.queries) {
            val query = expand(queryTemplate, vars) ?: continue
            val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8)
            val search = p.searchUrl.replace("{q}", encoded).replace("{base}", p.base)
            val html = get(search, p.headers, p.base + "/")
            val candidates = p.picks.flatMap { regex -> regex.findAll(html).mapNotNull { it.groupValues.getOrNull(1) } }
                .map { absolute(it.replace("\\/", "/"), p.base) }.distinct().take(p.maxCandidates)
            for (candidate in candidates) {
                val local = vars.toMutableMap().apply { put("page", candidate) }
                var current = ""
                var failed = false
                for (step in p.steps) {
                    val op = step.str("op")
                    val source = step.str("from").takeIf { it.isNotBlank() && it != "cur" }?.let(local::get) ?: current
                    val next = when (op) {
                        "set" -> expand(step.str("value"), local)
                        "http_get" -> expand(step.str("url"), local)?.let { get(it, p.headers, step.str("referer").ifBlank { candidate }) }
                        "regex" -> runCatching { Regex(step.str("pattern"), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(source)?.groupValues?.getOrNull(step["group"]?.jsonPrimitive?.intOrNull ?: 1) }.getOrNull()
                        "json_path" -> jsonPath(source, step.str("path"))
                        "base64" -> runCatching { String(Base64.getDecoder().decode(source.filterNot(Char::isWhitespace)), StandardCharsets.UTF_8) }.getOrNull()
                        "rot13" -> source.map { c -> when(c) { in 'a'..'z' -> 'a'+(c-'a'+13)%26; in 'A'..'Z' -> 'A'+(c-'A'+13)%26; else -> c } }.joinToString("")
                        "reverse" -> source.reversed()
                        "replace" -> source.replace(step.str("pattern"), step.str("with"))
                        "require" -> source.takeIf { it.isNotBlank() && (step.str("contains").isBlank() || it.contains(step.str("contains"))) }
                        else -> null
                    }
                    if (next == null) { failed = true; break }
                    current = next
                    step.str("save").takeIf(String::isNotBlank)?.let { local[it] = current }
                }
                if (!failed) {
                    val url = (p.result.takeIf(String::isNotBlank)?.let(local::get) ?: current).trim()
                    if (url.startsWith("https://") || url.startsWith("http://")) {
                        hits += Hit(url, p.label, p.language, p.id, p.audioHeaders, p.delayMs)
                    }
                }
            }
            if (hits.isNotEmpty()) break
        }
        return hits
    }

    private fun get(url: String, headers: Map<String, String>, referer: String?): String {
        require(url.startsWith("https://") || url.startsWith("http://")) { "Only HTTP(S) provider URLs are allowed" }
        val builder = HttpRequest.newBuilder(URI(url)).timeout(java.time.Duration.ofSeconds(20)).GET()
            .header("User-Agent", "Mozilla/5.0 NuvioDesktop")
        headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v) }
        referer?.takeIf(String::isNotBlank)?.let { builder.header("Referer", it) }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) { "Provider HTTP ${response.statusCode()}" }
        return response.body().take(3 * 1024 * 1024)
    }

    private fun expand(value: String, vars: Map<String, String>): String? {
        var result = value
        Regex("""\{([A-Za-z0-9_]+)}""").findAll(value).forEach { m ->
            val replacement = vars[m.groupValues[1]] ?: return null
            result = result.replace(m.value, replacement)
        }
        return result
    }

    private fun absolute(value: String, base: String): String = runCatching { URI(base).resolve(value).toString() }.getOrDefault(value)

    private fun jsonPath(text: String, path: String): String? = runCatching {
        var node: JsonElement = Json.parseToJsonElement(text)
        path.split('.', '[', ']').filter(String::isNotBlank).forEach { key ->
            node = if (key.toIntOrNull() != null) node.jsonArray[key.toInt()] else node.jsonObject[key] ?: return null
        }
        node.jsonPrimitive.content
    }.getOrNull()

    private fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    private fun JsonElement.str(key: String): String = (this as? JsonObject)?.str(key).orEmpty()
    private fun JsonElement.strings(): List<String> = (this as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
    private fun JsonElement.stringMap(): Map<String, String> = (this as? JsonObject)?.mapNotNull { (k,v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty()

    companion object {
        const val DEFAULT_CONFIG_URL = "https://raw.githubusercontent.com/Claaude999/nupdip/main/dublaj_kaynaklari.json"
    }
}
