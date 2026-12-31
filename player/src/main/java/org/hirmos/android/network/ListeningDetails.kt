package org.hirmos.android.network

import org.json.JSONObject

data class LyricWord(val text: String, val startMs: Long, val endMs: Long?)
data class LyricLine(val text: String, val startMs: Long?, val words: List<LyricWord> = emptyList())

/** Same time convention as the web client. Preserve display order including untimed lines. */
class Lyrics private constructor(val lines: List<LyricLine>, val synced: Boolean, val adjustmentMs: Long, val temporary: Boolean,
    private val timeline: List<Pair<Long, Int>>) {
    constructor(lines: List<LyricLine>, synced: Boolean, adjustmentMs: Long, temporary: Boolean) :
        this(lines, synced, adjustmentMs, temporary, if (!synced) emptyList() else lines.mapIndexedNotNull { index, line ->
            line.startMs?.let { it to index }
        }.sortedBy { it.first })
    internal fun withAdjustment(value: Long) = if (value == adjustmentMs) this
        else Lyrics(lines, synced, value.coerceIn(-30_000L, 30_000L), temporary, timeline)
    internal val quality get() = when {
        lines.none { it.text.isNotBlank() } -> 0
        !synced -> 1
        lines.any { it.startMs != null && it.text.isNotBlank() && it.words.isNotEmpty() &&
            it.words.joinToString("") { word -> word.text } == it.text } -> 3
        else -> 2
    }

    fun activeLine(playbackMs: Long): Int {
        val elapsed = playbackMs + adjustmentMs
        var left = 0
        var right = timeline.size
        while (left < right) {
            val mid = (left + right) / 2
            if (timeline[mid].first <= elapsed) left = mid + 1 else right = mid
        }
        return timeline.getOrNull(left - 1)?.second ?: -1
    }

    fun seekPosition(index: Int): Long? = if (synced) lines.getOrNull(index)?.startMs?.let {
        (it - adjustmentMs).coerceAtLeast(0)
    } else null

    companion object {
        fun parse(json: JSONObject, bestTiming: Boolean = false): Lyrics {
            val offset = json.getLong("adjustmentMs").also { require(it in -30_000..30_000) }
            val docs = json.getJSONArray("lyrics")
            val availability = json.getString("availability")
            require(availability in setOf("available", "not_found", "temporarily_unavailable"))
            require(docs.length() <= 32)
            var first: List<LyricLine>? = null
            var best: Lyrics? = null
            for (i in 0 until docs.length()) {
                val doc = docs.getJSONObject(i)
                val rows = doc.getJSONArray("lines")
                require(rows.length() <= 10_000)
                if (rows.length() == 0) continue
                val lines = List(rows.length()) { j ->
                    val row = rows.getJSONObject(j)
                    val words = row.optJSONArray("words")
                    val parts = List(words?.length() ?: 0) { k ->
                        val word = words!!.getJSONObject(k)
                        LyricWord(word.getString("text"), requireNotNull(word.timing("startMs")), word.timing("endMs"))
                    }
                    LyricLine(row.getString("text"), row.timing("startMs"), parts)
                }
                val synced = doc.getBoolean("synced") && lines.any { it.startMs != null }
                if (bestTiming) {
                    val candidate = Lyrics(lines, synced, offset, false)
                    if (candidate.quality > (best?.quality ?: 0)) best = candidate
                    if (candidate.quality == 3) return candidate
                    continue
                }
                if (synced) return Lyrics(lines, true, offset, false)
                if (first == null) first = lines
            }
            return best ?: Lyrics(first.orEmpty(), false, offset, availability != "not_found" && first == null)
        }
        private fun JSONObject.timing(name: String) = if (isNull(name)) null else getLong(name).also { require(it in 0..86_400_000) }
    }
}

data class TrackLookup(val found: Map<String, RemoteTrack>, val missing: Set<String>, val retryAfterMs: Long = 0) {
    companion object {
        fun parse(json: JSONObject, requested: List<String>): TrackLookup {
            val rows = json.getJSONArray("tracks")
            require(rows.length() <= requested.size)
            val found = List(rows.length()) { OnlineJson.track(rows.getJSONObject(it)).also { track ->
                require(track.id in requested)
            } }.associateBy { it.id }
            val failures = json.optJSONArray("failures")
            val missing = mutableSetOf<String>()
            var retry = 0L
            for (i in 0 until (failures?.length() ?: 0)) {
                val entry = failures!!.getJSONObject(i)
                val id = entry.getString("reference")
                require(id in requested && id !in found)
                if (entry.getString("code") == "not_found") missing.add(id)
                retry = maxOf(retry, entry.optLong("retryAfterMs", 0).coerceIn(0, 604800000))
            }
            return TrackLookup(found, missing, retry)
        }
    }
}
