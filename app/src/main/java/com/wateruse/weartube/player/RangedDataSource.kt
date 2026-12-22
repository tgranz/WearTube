package com.wateruse.weartube.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.wateruse.weartube.data.Net
import com.wateruse.weartube.data.PlaybackBlockedException
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream

/**
 * DataSource for googlevideo streams.
 *
 * googlevideo rules:
 *  - Every request must carry a bounded Range. No Range, or an open-ended
 *    `bytes=N-`, is refused outright.
 *  - The stream User-Agent must match the InnerTube client that issued the URL.
 *
 * ExoPlayer is fed a stable `wt://stream/<id>/<kind>/<height>` URI so the media
 * item never holds a URL that can go stale; the real URL is looked up per chunk
 * (see [StreamUrls]). A refused URL is replaced here once, because a surfaced
 * error tears down the track.
 */
@OptIn(UnstableApi::class)
class RangedDataSource : BaseDataSource(/* isNetwork = */ true) {

    class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = RangedDataSource()
    }

    companion object {
        private const val READ_SIZE = 256L shl 10
        private const val MAX_ATTEMPTS = 5
    }

    private var spec: DataSpec? = null
    private var body: InputStream? = null
    private var response: Response? = null

    private var videoId: String = ""
    private var kind: StreamUrls.Kind = StreamUrls.Kind.PROGRESSIVE
    private var height: Int = 0
    private var directUrl: String? = null   // non-wt:// URIs (unused today, kept honest)

    private var position = 0L
    private var limit = C.LENGTH_UNSET.toLong()
    private var total = C.LENGTH_UNSET.toLong()
    private var chunkRemaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        position = dataSpec.position
        transferInitializing(dataSpec)

        val parsed = StreamUrls.parse(dataSpec.uri.toString())
        if (parsed != null) {
            videoId = parsed.first
            kind = parsed.second
            height = parsed.third
            directUrl = null
        } else {
            directUrl = dataSpec.uri.toString()
        }

        openChunk()

        limit = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.position + dataSpec.length
            total != C.LENGTH_UNSET.toLong() -> total
            else -> C.LENGTH_UNSET.toLong()
        }

        opened = true
        transferStarted(dataSpec)
        return if (limit == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else limit - dataSpec.position
    }

    private fun openChunk() {
        closeStream()
        val dataSpec = spec ?: throw IOException("not opened")
        val hardEnd = when {
            limit != C.LENGTH_UNSET.toLong() -> limit
            total != C.LENGTH_UNSET.toLong() -> total
            else -> Long.MAX_VALUE
        }

        val end = minOf(position + READ_SIZE, hardEnd) - 1
        if (end < position) { chunkRemaining = 0; return }

        var target = directUrl?.let { StreamUrls.Target(it, "") }
            ?: StreamUrls.current(videoId, kind, height)
            ?: throw IOException("no stream URL available")
        var replaced = false
        var attempt = 0
        while (true) {
            val req = Request.Builder()
                .url(target.url)
                .header("Range", "bytes=$position-$end")
                .header("User-Agent", target.userAgent)
                .header("Accept", "*/*")
                .build()

            val resp = try {
                Net.client.newCall(req).execute()
            } catch (e: IOException) {
                attempt++
                if (attempt >= MAX_ATTEMPTS) throw e
                Thread.sleep(backoffMs(attempt))
                continue
            }

            if (resp.code == 200 || resp.code == 206) {
                finishChunk(resp)
                return
            }

            val code = resp.code
            resp.close()
            attempt++
            if (code == 429) {
                StreamUrls.markRateLimited()
                throw PlaybackBlockedException("YouTube is rate-limiting this network. Try again later.")
            }
            // usually expiry, or the watch changed IP address since the URL was issued
            if (code == 403 && directUrl == null && !replaced) {
                val next = StreamUrls.replacement(videoId, kind, height, refused = target.url)
                if (next != null) {
                    target = next
                    replaced = true
                    continue
                }
            }
            if (attempt < MAX_ATTEMPTS && code >= 500) {
                Thread.sleep(backoffMs(attempt))
                continue
            }
            android.util.Log.w("WTStream", "chunk $code range=$position-$end kind=$kind")
            throw HttpDataSource.InvalidResponseCodeException(
                code, null, null, emptyMap(), dataSpec, ByteArray(0)
            )
        }
    }

    /** Steep backoff: hammering is what trips the bot checks in the first place. */
    private fun backoffMs(attempt: Int): Long = minOf(4_000L, 250L * (1L shl attempt))

    private fun finishChunk(resp: Response) {
        resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.let { total = it }
        if (resp.code == 200) {
            resp.body?.contentLength()?.takeIf { it > 0 }
                ?.let { if (total == C.LENGTH_UNSET.toLong()) total = position + it }
        }
        response = resp
        body = resp.body?.byteStream() ?: throw IOException("empty body")
        chunkRemaining = resp.body!!.contentLength().let { if (it >= 0) it else READ_SIZE }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val remainingOverall = if (limit == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else limit - position
        if (remainingOverall <= 0) return C.RESULT_END_OF_INPUT

        if (chunkRemaining <= 0) {
            if (total != C.LENGTH_UNSET.toLong() && position >= total) return C.RESULT_END_OF_INPUT
            openChunk()
            if (chunkRemaining <= 0) return C.RESULT_END_OF_INPUT
        }

        val want = minOf(length.toLong(), chunkRemaining, remainingOverall).toInt()
        val n = try {
            body!!.read(buffer, offset, want)
        } catch (e: IOException) {
            // Mid-chunk connection death: re-open at the current offset rather
            // than failing the track.
            chunkRemaining = 0
            openChunk()
            if (chunkRemaining <= 0) return C.RESULT_END_OF_INPUT
            body!!.read(buffer, offset, minOf(length.toLong(), chunkRemaining).toInt())
        }
        if (n == -1) {
            chunkRemaining = 0
            return read(buffer, offset, length)
        }
        position += n
        chunkRemaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = spec?.uri

    private fun closeStream() {
        try { body?.close() } catch (_: IOException) {}
        try { response?.close() } catch (_: Exception) {}
        body = null
        response = null
        chunkRemaining = 0
    }

    override fun close() {
        closeStream()
        if (opened) {
            opened = false
            transferEnded()
        }
        spec = null
        total = C.LENGTH_UNSET.toLong()
        limit = C.LENGTH_UNSET.toLong()
    }
}
