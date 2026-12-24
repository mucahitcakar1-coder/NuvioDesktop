package com.nuvio.app.features.audiosync

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Conservative two-source dub alignment. It compares short PCM windows from the original and dub,
 * looking for shared music/effects energy. If the windows do not agree clearly, it returns null and
 * leaves the provider's configured delay untouched.
 */
internal object DesktopDubAudioSync {
    private const val SAMPLE_RATE = 16_000
    private const val FRAME_SAMPLES = 160 // 10 ms
    private const val MAX_LAG_FRAMES = 1_500 // +/- 15 s
    private const val ORIGINAL_WINDOW_MS = 12_000L
    private const val DUB_WINDOW_MS = ORIGINAL_WINDOW_MS + MAX_LAG_FRAMES * 20L
    private const val MIN_WINDOWS = 3
    private const val MIN_SCORE = 0.18
    private const val MIN_PEAK_MARGIN = 0.025

    data class Fit(val offsetMs: Double, val slope: Double, val confidence: Double) {
        fun lagAtMs(positionMs: Long): Int =
            (offsetMs + slope * positionMs).toInt().coerceIn(-15_000, 15_000)
    }

    private data class Point(val positionMs: Double, val lagMs: Double, val score: Double)

    fun analyze(
        videoUrl: String,
        videoHeaders: Map<String, String>,
        dubUrl: String,
        dubHeaders: Map<String, String>,
        durationMs: Long,
    ): Fit? {
        if (durationMs < 240_000L || !LibmpvSpotReader.isUnmetered()) return null
        val positions = listOf(0.08, 0.32, 0.58, 0.82)
            .map { (durationMs * it).toLong().coerceIn(30_000L, durationMs - DUB_WINDOW_MS - 1_000L) }
            .distinct()
        if (positions.size < MIN_WINDOWS || positions.last() - positions.first() < 120_000L) return null

        val points = ArrayList<Point>()
        for (position in positions) {
            val original = read(videoUrl, videoHeaders, position, ORIGINAL_WINDOW_MS, null) ?: continue
            val dubStart = (position - MAX_LAG_FRAMES * 10L).coerceAtLeast(0L)
            val dub = read(dubUrl, dubHeaders, dubStart, DUB_WINDOW_MS + (position - dubStart - MAX_LAG_FRAMES * 10L), "tr") ?: continue
            val estimate = correlate(original, dub, position - dubStart) ?: continue
            if (estimate.second >= MIN_SCORE) points += Point(position.toDouble(), estimate.first, estimate.second)
        }
        if (points.size < MIN_WINDOWS) return null
        val medianLag = points.map { it.lagMs }.sorted()[points.size / 2]
        val consistent = points.filter { abs(it.lagMs - medianLag) <= 600.0 }
        if (consistent.size < MIN_WINDOWS) return null
        val meanX = consistent.map { it.positionMs }.average()
        val meanY = consistent.map { it.lagMs }.average()
        val sxx = consistent.sumOf { (it.positionMs - meanX) * (it.positionMs - meanX) }
        if (sxx <= 1.0) return null
        val slope = consistent.sumOf { (it.positionMs - meanX) * (it.lagMs - meanY) } / sxx
        if (abs(slope) > 0.01) return null
        val offset = meanY - slope * meanX
        val residual = sqrt(consistent.map { (it.lagMs - (offset + slope * it.positionMs)).let { d -> d * d } }.average())
        if (residual > 350.0) return null
        return Fit(offset, slope, consistent.map { it.score }.average())
    }

    private fun read(
        url: String,
        headers: Map<String, String>,
        startMs: Long,
        durationMs: Long,
        language: String?,
    ): FloatArray? {
        val expectedBytes = durationMs * SAMPLE_RATE * 4L / 1_000L
        val samples = ArrayList<Float>(minOf(Int.MAX_VALUE.toLong(), durationMs * SAMPLE_RATE / 1_000L).toInt())
        val request = AudioSyncSpotRequest(
            url = url,
            headers = headers,
            spotsMs = listOf(startMs),
            spotMs = durationMs,
            targetBytes = expectedBytes,
            maxBytes = expectedBytes + 1_000_000L,
            minSpotMs = durationMs,
            audioLanguage = language,
        )
        val result = LibmpvSpotReader.read(request, object : AudioSyncSpotSink {
            override fun isCancelled(): Boolean = false
            override fun onPcm(pcm: FloatArray, count: Int, sampleRate: Int, timeUs: Long) {
                if (sampleRate != SAMPLE_RATE || count <= 0) return
                for (index in 0 until count) samples.add(pcm[index])
            }
            override fun onSpotEnd() = Unit
        })
        if (result.failure != null || samples.size < SAMPLE_RATE * 8) return null
        return FloatArray(samples.size) { samples[it] }
    }

    private fun correlate(original: FloatArray, dub: FloatArray, dubLeadMs: Long): Pair<Double, Double>? {
        val a = features(original)
        val b = features(dub)
        if (a.isEmpty() || b.isEmpty()) return null
        val leadFrames = (dubLeadMs / 10L).toInt()
        val maxLag = minOf(MAX_LAG_FRAMES, b[0].size - a[0].size - leadFrames)
        if (maxLag < 100) return null
        var bestLag = 0
        var best = Double.NEGATIVE_INFINITY
        var second = Double.NEGATIVE_INFINITY
        for (lag in -minOf(MAX_LAG_FRAMES, leadFrames)..maxLag) {
            val startB = leadFrames + lag
            if (startB < 0 || startB + a[0].size > b[0].size) continue
            var score = 0.0
            var used = 0
            for (band in a.indices) {
                val value = pearson(a[band], b[band], startB)
                if (value != null) { score += value; used++ }
            }
            if (used == 0) continue
            score /= used
            if (score > best) { second = best; best = score; bestLag = lag }
            else if (score > second && abs(lag - bestLag) > 40) second = score
        }
        if (!best.isFinite() || best - second < MIN_PEAK_MARGIN) return null
        return (bestLag * 10.0) to best
    }

    /** Three cheap bands: amplitude, low-pass residual, and high-frequency sample slope. */
    private fun features(pcm: FloatArray): Array<DoubleArray> {
        val count = pcm.size / FRAME_SAMPLES
        if (count < 500) return emptyArray()
        val full = DoubleArray(count)
        val low = DoubleArray(count)
        val high = DoubleArray(count)
        var previous = 0.0
        for (frame in 0 until count) {
            var fullEnergy = 0.0
            var lowEnergy = 0.0
            var highEnergy = 0.0
            var smooth = 0.0
            val start = frame * FRAME_SAMPLES
            for (i in 0 until FRAME_SAMPLES) {
                val sample = pcm[start + i].toDouble()
                smooth += (sample - smooth) * 0.08
                fullEnergy += sample * sample
                lowEnergy += smooth * smooth
                val delta = sample - previous
                highEnergy += delta * delta
                previous = sample
            }
            full[frame] = ln(fullEnergy / FRAME_SAMPLES + 1e-10)
            low[frame] = ln(lowEnergy / FRAME_SAMPLES + 1e-10)
            high[frame] = ln(highEnergy / FRAME_SAMPLES + 1e-10)
        }
        return arrayOf(onsets(full), onsets(low), onsets(high))
    }

    private fun onsets(values: DoubleArray): DoubleArray =
        DoubleArray(values.size - 1) { max(0.0, values[it + 1] - values[it]) }

    private fun pearson(a: DoubleArray, b: DoubleArray, startB: Int): Double? {
        val n = a.size
        var sumA = 0.0; var sumB = 0.0
        for (i in 0 until n) { sumA += a[i]; sumB += b[startB + i] }
        val meanA = sumA / n; val meanB = sumB / n
        var cov = 0.0; var varA = 0.0; var varB = 0.0
        for (i in 0 until n) {
            val da = a[i] - meanA
            val db = b[startB + i] - meanB
            cov += da * db; varA += da * da; varB += db * db
        }
        val denominator = sqrt(varA * varB)
        return if (denominator > 1e-12) cov / denominator else null
    }
}
