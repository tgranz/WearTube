package com.wateruse.weartube.player

import android.util.Log
import com.wateruse.weartube.data.StreamBundle
import kotlinx.coroutines.runBlocking

/**
 * Stable wt:// URIs for googlevideo streams, and the real URL behind each one.
 *
 * ExoPlayer never holds a googlevideo URL directly, so one that expires can be
 * swapped underneath it. A URL is reused for as long as it works: every
 * replacement costs a player API call, and repeating those is what gets a network
 * rate limited. A URL that stops after ~1MB means the issuing client now needs a
 * PO token — change the client (InnerTube.playerClients), don't re-request URLs.
 */
object StreamUrls {

    enum class Kind { VIDEO, AUDIO, PROGRESSIVE }

    data class Target(val url: String, val userAgent: String)

    private const val SCHEME = "wt"

    /** A URL refused this soon after being issued has not expired; asking again won't help. */
    private const val MIN_REFRESH_AGE_MS = 30_000L
    private const val RATE_LIMIT_COOLDOWN_MS = 120_000L

    @Volatile
    private var rateLimitedUntil = 0L

    /** YouTube said so itself (HTTP 429); leave it alone for a while. */
    fun markRateLimited() {
        rateLimitedUntil = System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
    }

    fun looksRateLimited(): Boolean = System.currentTimeMillis() < rateLimitedUntil

    /** Build the stable URI handed to ExoPlayer; the real URL is resolved per read. */
    fun uriFor(videoId: String, kind: Kind, height: Int): String =
        "$SCHEME://stream/$videoId/${kind.name}/$height"

    fun parse(uri: String): Triple<String, Kind, Int>? {
        if (!uri.startsWith("$SCHEME://stream/")) return null
        val parts = uri.removePrefix("$SCHEME://stream/").split("/")
        if (parts.size < 3) return null
        val kind = runCatching { Kind.valueOf(parts[1]) }.getOrNull() ?: return null
        return Triple(parts[0], kind, parts[2].toIntOrNull() ?: 0)
    }

    private fun targetFrom(bundle: StreamBundle, kind: Kind, height: Int): Target? {
        val choice = bundle.choices.firstOrNull { it.height == height } ?: bundle.choices.firstOrNull()
        val url = when (kind) {
            Kind.VIDEO -> choice?.videoUrl
            Kind.AUDIO -> choice?.audioUrl ?: bundle.choices.firstNotNullOfOrNull { it.audioUrl }
            Kind.PROGRESSIVE -> choice?.muxedUrl
        } ?: return null
        return Target(url, bundle.streamUa)
    }

    /** Where to read this track from. Only calls the player API when nothing is cached. */
    fun current(videoId: String, kind: Kind, height: Int): Target? =
        targetFrom(runBlocking { StreamResolver.resolve(videoId) }, kind, height)

    /** A different URL for a track whose [refused] one failed, or null when there is none to be had. */
    fun replacement(videoId: String, kind: Kind, height: Int, refused: String): Target? {
        val cached = runBlocking { StreamResolver.resolve(videoId) }
        var target = targetFrom(cached, kind, height)
        // The other track may already have re-resolved; one response covers both.
        if (target?.url == refused) {
            val age = System.currentTimeMillis() - cached.resolvedAtMs
            if (looksRateLimited() || age < MIN_REFRESH_AGE_MS) return null
            Log.i("WTStream", "re-resolving $videoId: $kind ${height}p URL refused after ${age / 1000}s")
            val fresh = runBlocking {
                StreamResolver.resolve(videoId, forceFresh = true, startClient = cached.clientIndex)
            }
            target = targetFrom(fresh, kind, height)
        }
        return target?.takeIf { it.url != refused }
    }
}
