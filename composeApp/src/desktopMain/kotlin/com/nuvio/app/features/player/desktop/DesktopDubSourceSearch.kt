package com.nuvio.app.features.player.desktop

import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Executes the declarative, non-executable subset of the public NuvioDub recipe format.
 * Unsupported/obfuscated recipes fail closed; this class never evaluates JavaScript or bypasses DRM.
 */
internal class DesktopDubSourceSearch(
    private val configUrl: String = DEFAULT_CONFIG_URL,
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
) {
    data class Request(
        val imdbId: String? = null, val title: String? = null, val year: Int? = null,
        val movie: Boolean = true, val season: Int? = null, val episode: Int? = null,
        val tmdbId: String? = null,
    )
    data class Hit(
        val url: String, val label: String, val language: String, val providerId: String,
        val headers: Map<String, String>, val delayMs: Int,
    )
    private data class Provider(
        val id: String, val label: String, val language: String, val base: String,
        val headers: Map<String, String>, val audioHeaders: Map<String, String>,
        val movieQueries: List<String>, val seriesQueries: List<String>, val searchUrl: String,
        val picks: List<Regex>, val steps: List<JsonObject>, val result: String,
        val delayMs: Int, val maxCandidates: Int,
    )
    private data class ConfigCache(val expiresAt: Long, val text: String)
    @Volatile private var configCache: ConfigCache? = null
    private val resultCache = ConcurrentHashMap<String, Pair<Long, List<Hit>>>()
    private val workers = Executors.newFixedThreadPool(13) { task -> Thread(task, "nuvio-dub-search").apply { isDaemon = true } }

    fun find(request: Request): List<Hit> {
        val key = listOf(request.imdbId, request.tmdbId, request.title, request.year, request.movie, request.season, request.episode).joinToString("|")
        resultCache[key]?.takeIf { it.first > System.currentTimeMillis() }?.let { return it.second }
        val root = Json.parseToJsonElement(loadConfig()).jsonObject
        if ((root["schemaVersion"]?.int() ?: 1) > 1 || root["autoSearch"]?.bool() == false) return emptyList()
        val providers = root["providers"]?.arr().orEmpty().mapNotNull(::provider)
        val vars = linkedMapOf<String, String>()
        request.imdbId?.let { vars["imdb"] = it }
        request.tmdbId?.let { vars["tmdb"] = it; vars["tmdbId"] = it }
        request.title?.let {
            vars["title_raw"] = it
            vars["title"] = it.replace(Regex("""\s+\(\d{4}\)$"""), "").trim()
            vars["title_tmdb"] = vars["title"]
        }
        request.year?.let { vars["year"] = it.toString() }
        request.season?.let { vars["season"] = it.toString() }
        request.episode?.let { vars["episode"] = it.toString() }
        val futures = providers.map { p -> workers.submit<List<Hit>> {
            runCatching { findProvider(p, vars, request.movie) }.getOrDefault(emptyList())
        } }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        val hits = futures.flatMap { future ->
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) emptyList() else runCatching { future.get(remaining, TimeUnit.NANOSECONDS) }.getOrDefault(emptyList())        }
            .distinctBy { it.url }.take(2)
        resultCache[key] = System.currentTimeMillis() + 5 * 60_000L to hits
        return hits
    }

    private fun loadConfig(): String {
        configCache?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let { return it.text }
        val text = get(configUrl, emptyMap())
        configCache = ConfigCache(System.currentTimeMillis() + 6 * 60 * 60_000L, text)
        return text
    }

    private fun provider(e: JsonElement): Provider? = runCatching {
        val v = e.obj()
        if (v["enabled"]?.bool() == false) return@runCatching null
        val id = v.str("id")
        val base = v.str("base").trimEnd('/')
        if (id.isBlank() || !base.startsWith("https://")) return@runCatching null
        val search = v["search"]?.obj() ?: return@runCatching null
        val picks = search["pick"]?.strings().orEmpty().mapNotNull { pattern ->
            runCatching { Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)) }.getOrNull()
        }
        val steps = v["steps"]?.arr().orEmpty().mapNotNull { it as? JsonObject }
        if (picks.isEmpty() || steps.isEmpty() || steps.size > 40) return@runCatching null
        Provider(
            id, v.str("label").ifBlank { "Türkçe Dublaj" }, v.str("lang").ifBlank { "tr" }, base,
            v["headers"]?.stringMap().orEmpty(), v["audioHeaders"]?.stringMap().orEmpty(),
            // Nupdip schema stores movie queries at the provider root ("queries")
            // and series queries as a root-level string array ("series"). Accept the
            // older nested-object form too, so existing configs remain compatible.
            v["movie"]?.let { movie ->
                if (movie is JsonArray) movie.strings() else movie.obj()["queries"]?.strings().orEmpty()
            }?.takeIf { it.isNotEmpty() } ?: v["queries"]?.strings().orEmpty(),
            v["series"]?.let { series ->
                if (series is JsonArray) series.strings() else series.obj()["queries"]?.strings().orEmpty()
            }.orEmpty(),
            search.str("url"), picks, steps, v.str("result"),
            v["audioDelayMs"]?.int()?.coerceIn(-120_000, 120_000) ?: 0,
            search["maxCandidates"]?.int()?.coerceIn(1, 6) ?: 3,
        )
    }.getOrNull()

    private fun findProvider(p: Provider, vars: Map<String, String>, movie: Boolean): List<Hit> {
        val queries = (if (movie) p.movieQueries else p.seriesQueries).ifEmpty { listOf("{title}") }
        val found = mutableListOf<Hit>()
        for (query in queries) {
            // Match Android: don't run a query when a required placeholder (for example {imdb}) is absent.
            val unresolved = Regex("""\{([A-Za-z0-9_]+)}""").findAll(query)
                .any { vars[it.groupValues[1]].isNullOrBlank() }
            if (unresolved) continue
            val q = interpolate(query, vars)
            val searchUrl = interpolate(p.searchUrl, vars + mapOf("q" to URLEncoder.encode(q, "UTF-8"), "base" to p.base))
            val (method, url, body) = parseRequest(searchUrl, p.base)
            val searchHeaders = if (p.headers.keys.any { it.equals("Referer", true) }) p.headers
                else p.headers + ("Referer" to "${p.base}/")
            val html = request(url, searchHeaders, method, body, if (method == "POST") "application/json" else null)
            val candidates = p.picks.flatMap { regex ->
                regex.findAll(html).mapNotNull { m -> m.groupValues.getOrNull(1)?.takeIf(String::isNotBlank) }
            }.map { it.replace("\\/", "/") }.map { resolve(p.base, it) }
                .filter(::isSafeHttpUrl).distinct().take(p.maxCandidates)
            for (candidate in candidates) {
                val state = linkedMapOf<String, String>("url" to candidate, "cur" to candidate, "page" to candidate, "html" to html, "base" to p.base)
                state["playerUrl"] = candidate
                state["playerOrigin"] = runCatching {
                    val uri = URI(candidate)
                    "${uri.scheme}://${uri.host}" + if (uri.port >= 0) ":${uri.port}" else ""
                }.getOrDefault(p.base)
                state.putAll(vars)
                var failed = false
                for (step in p.steps) {
                    if (!runStep(step, state, p, vars)) { failed = true; break }
                }
                if (failed) continue
                val result = state[p.result]?.takeIf(String::isNotBlank) ?: interpolate(p.result.ifBlank { state["url"].orEmpty() }, state)
                if (!isSafeHttpUrl(result)) continue
                val audioHeaders = p.audioHeaders.mapValues { (_, value) -> interpolate(value, state + ("base" to p.base)) }
                found += Hit(result, p.label, p.language, p.id, audioHeaders, p.delayMs)
            }
        }
        return found
    }

    private fun runStep(s: JsonObject, state: MutableMap<String, String>, p: Provider, vars: Map<String, String>): Boolean {
        val op = s.str("op").lowercase()
        val from = s.str("from").ifBlank { "cur" }
        val input = state[from] ?: state["cur"].orEmpty()
        val asName = s.str("as").ifBlank { "cur" }
        fun save(value: String) { state[asName] = value; state["cur"] = value }
        return runCatching {
            when (op) {
                "set" -> save(interpolate(s.str("value").ifBlank { s.str("url") }, state + vars))
                "http_get" -> {
                    val url = resolve(p.base, interpolate(s.str("url").ifBlank { input }, state + vars))
                    if (!isSafeHttpUrl(url)) return false
                    val headers = p.headers + s["headers"].stringMap() + s.str("referer").takeIf(String::isNotBlank)?.let { mapOf("Referer" to interpolate(it, state + vars)) }.orEmpty()
                    save(get(url, headers))
                }
                "http_post" -> {
                    val url = resolve(p.base, interpolate(s.str("url"), state + vars))
                    if (!isSafeHttpUrl(url)) return false
                    val form = s["form"]?.obj()?.entries?.joinToString("&") { (k, v) ->
                        URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(interpolate(v.primitiveText(), state + vars), "UTF-8")
                    }
                    val payload = interpolate(s.str("body").ifBlank { s["data"]?.toString().orEmpty() }, state + vars)
                    val headers = p.headers + s["headers"].stringMap() + s.str("referer").takeIf(String::isNotBlank)?.let { mapOf("Referer" to interpolate(it, state + vars)) }.orEmpty()
                    save(request(url, headers, "POST", form ?: payload, if (form != null) "application/x-www-form-urlencoded" else "application/json"))
                }
                "regex" -> {
                    val patterns = (s["patterns"]?.strings() ?: listOf(s.str("pattern"))).filter(String::isNotBlank).map { interpolate(it, state + vars) }
                    val group = s["group"]?.int() ?: 1
                    val value = patterns.firstNotNullOfOrNull { pattern ->
                        Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                            .find(input)?.groupValues?.getOrNull(group)
                    } ?: return false
                    save(value)
                }
                "json_path" -> {
                    val root = Json.parseToJsonElement(input)
                    val path = s.str("path").removePrefix("$.").split(".")
                    val value = path.fold(root as JsonElement?) { node, key ->
                        node?.let { if (it is JsonArray) key.toIntOrNull()?.let(it::getOrNull) else it.obj()[key] }
                    } ?: return false
                    save(value.primitiveText())
                }
                "base64" -> save(String(Base64.getDecoder().decode(input.trim()), StandardCharsets.UTF_8))
                "rot13" -> save(input.map { c -> when (c) { in 'a'..'z' -> 'a' + (c-'a'+13)%26; in 'A'..'Z' -> 'A'+(c-'A'+13)%26; else -> c } }.joinToString(""))
                "reverse" -> save(input.reversed())
                "trim" -> save(input.trim())
                "replace" -> {
                    val pattern = s.str("pattern")
                    val replacement = interpolate(s.str("with").ifBlank { s.str("replacement") }, state + vars)
                    save(if (pattern.isBlank()) input.replace(s.str("from"), replacement) else Regex(pattern).replace(input, replacement.replace(Regex("""\\([1-9])"""), "$" + "$1")))
                }
                "shift_key" -> {
                    val key = s.str("key").map { it.code }
                    if (key.isEmpty()) return false
                    val mod = s["mod"]?.int() ?: 256
                    val add = s["add"]?.int() ?: 0
                    val direction = s.str("dir").lowercase()
                    val transformed = input.mapIndexed { index, ch ->
                        val delta = key[index % key.size] + add
                        val shifted = if (direction == "sub" || direction == "subtract" || direction == "-") ch.code - delta else ch.code + delta
                        Math.floorMod(shifted, mod).toChar()
                    }.joinToString("")
                    save(transformed)
                }
                "require" -> if (input.isBlank()) return false else save(input)
                "check" -> {
                    val pattern = s.str("pattern")
                    val options = if (s["ignoreCase"]?.bool() == false) emptySet() else setOf(RegexOption.IGNORE_CASE)
                    val match = pattern.takeIf(String::isNotBlank)?.let { Regex(it, options).find(input) }
                    val expectKey = s.str("expect")
                    val expected = state[expectKey] ?: vars[expectKey]
                    val skipIfVerified = s["skipIfImdbVerified"]?.bool() == true && state["imdbVerified"] == "true"
                    if (expectKey == "imdb" && vars["imdb"] == null) {
                        // IMDb validation is optional when metadata does not contain an IMDb ID.
                    } else if (!skipIfVerified && match != null && expectKey == "imdb") {
                        if (match.groupValues.getOrNull(1) != vars["imdb"]) return false
                        state["imdbVerified"] = "true"
                    } else if (!skipIfVerified && match != null && expectKey == "year" && vars["year"] != null) {
                        val actualYear = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return false
                        val expectedYear = vars["year"]!!.toInt()
                        val tolerance = s["tolerance"]?.int() ?: 0
                        if (kotlin.math.abs(actualYear - expectedYear) > tolerance) return false
                    } else if (!skipIfVerified && match != null && expected != null) {
                        val actual = match.groupValues.getOrNull(1).orEmpty()
                        if (!actual.contains(expected, ignoreCase = s["ignoreCase"]?.bool() != false)) return false
                    } else if (!skipIfVerified && s["required"]?.bool() == true && match == null) return false
                }
                "hls_audio" -> {
                    val playlistUrl = resolve(p.base, input)
                    if (!isSafeHttpUrl(playlistUrl)) return false
                    val headers = p.headers + s["headers"].stringMap() + s.str("referer").takeIf(String::isNotBlank)?.let { mapOf("Referer" to interpolate(it, state + vars)) }.orEmpty()
                    val playlist = get(playlistUrl, headers)
                    val audioRenditions = Regex("""(?m)^#EXT-X-MEDIA:.*?TYPE=AUDIO.*?URI="([^"]+)".*$""").findAll(playlist).toList()
                    val requestedLang = s.str("lang").ifBlank { "tr" }
                    val chosen = audioRenditions.firstOrNull {
                        Regex("""(?i)(?:LANGUAGE|NAME)="?${Regex.escape(requestedLang)}"?""").containsMatchIn(it.value)
                    } ?: audioRenditions.firstOrNull()
                    val audio = chosen?.let { resolve(playlistUrl, it.groupValues[1]) } ?: playlistUrl
                    save(audio)
                }
                // These recipes execute obfuscated player code or proprietary payload transforms.
                // They are deliberately unsupported rather than treated as DRM/access-control bypass.
                "js_unpack", "rapidrame_decode", "rsc_enc_decrypt", "js_object",
                "pichive_sign", "xor_b64" -> return false
                else -> return false
            }
            true
        }.getOrDefault(false)
    }

    private fun parseRequest(raw: String, base: String): Triple<String, String, String?> {
        val trimmed = raw.trim()
        if (trimmed.startsWith("POST ", true)) {
            val rest = trimmed.substringAfter(' ').trim()
            val split = rest.indexOf(' ')
            val url = resolve(base, if (split < 0) rest else rest.substring(0, split))
            val rawBody = rest.substringAfter(" ", "").takeIf(String::isNotBlank)
            val body = rawBody?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            return Triple("POST", url, body)
        }
        return Triple("GET", resolve(base, trimmed), null)
    }

    private fun request(url: String, headers: Map<String, String>, method: String = "GET", body: String? = null, contentType: String? = null): String {
        require(isSafeHttpUrl(url)) { "Only HTTP(S) sources are supported" }
        val builder = HttpRequest.newBuilder(URI(url)).timeout(java.time.Duration.ofSeconds(15))
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (method == "POST") {
            builder.header("Content-Type", contentType ?: "application/json")
            builder.POST(HttpRequest.BodyPublishers.ofString(body.orEmpty()))
        } else builder.GET()
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString()).body()
    }
    private fun get(url: String, headers: Map<String, String>): String = request(url, headers)
    private fun resolve(base: String, path: String): String = runCatching { URI(base).resolve(path).toString() }.getOrDefault(path)
    private fun isSafeHttpUrl(value: String): Boolean = runCatching {
        val u = URI(value); (u.scheme == "https" || u.scheme == "http") && !u.host.isNullOrBlank()
    }.getOrDefault(false)
    private fun interpolate(value: String, vars: Map<String, String>): String =
        Regex("""\{([A-Za-z0-9_]+)}""").replace(value) { m ->
            vars[m.groupValues[1]].orEmpty()
        }

    private fun JsonElement?.obj(): JsonObject = this as? JsonObject ?: buildJsonObject { }
    private fun JsonElement?.arr(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())
    private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonElement.primitiveText(): String = (this as? JsonPrimitive)?.contentOrNull ?: toString()
    private fun JsonObject.str(key: String): String = this[key]?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    private fun JsonElement.str(key: String): String = obj().str(key)
    private fun JsonElement.strings(): List<String> = (this as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    private fun JsonElement?.stringMap(): Map<String, String> = (this as? JsonObject)?.mapNotNull { (k,v) ->
        (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
    }?.toMap().orEmpty()
    private fun interpolateUrlTemplate(value: String): String = value

    companion object {
        const val DEFAULT_CONFIG_URL = "https://raw.githubusercontent.com/mucahitcakar1-coder/nupdip/main/dublaj_kaynaklari.json"
    }
}
