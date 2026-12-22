package uz.plugin.audio_player.sources

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** One HTTP download into an [AudioCacheStore], limited to [maxFileBytes]. */
internal class AudioDownload(
    private val url: String,
    private val headers: Map<String, String>?,
    private val key: String,
    private val store: AudioCacheStore,
    private val maxFileBytes: Long,
) {
    @Volatile
    private var cancelled = false

    @Volatile
    private var connection: HttpURLConnection? = null

    /** Makes a running [run] fail without storing anything. */
    fun cancel() {
        cancelled = true
    }

    /** Ends a blocked read after [cancel]. Closes a socket, so it must not run on the main thread. */
    fun disconnect() {
        connection?.disconnect()
    }

    /** Downloads on the calling thread and returns the cached file. */
    fun run(): File {
        checkNotCancelled()
        val connection = URL(url).openConnection() as? HttpURLConnection
            ?: throw AudioCacheException("Only http and https audio can be cached")
        this.connection = connection
        try {
            checkNotCancelled()
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            headers?.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            checkResponse(connection)
            val part = store.createPart(key)
            try {
                connection.inputStream.use { copy(it, part) }
                return store.commit(part, key) { cancelled }
            } finally {
                part.delete()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun checkResponse(connection: HttpURLConnection) {
        val status = connection.responseCode
        if (status !in 200..299) throw AudioCacheException("Audio download failed with HTTP $status")
        val type = connection.contentType.orEmpty().lowercase()
        if (NOT_AUDIO.any { it in type }) throw AudioCacheException("The response is not an audio file")
        val length = connection.contentLengthLong
        if (length > maxFileBytes) throw AudioCacheException(TOO_LARGE)
        if (length > 0 && !store.hasRoom(length, key)) throw AudioCacheException(AudioCacheStore.FULL)
        // Icecast and Shoutcast radio never ends.
        val isRadio = connection.headerFields.keys.any { it?.startsWith("icy-", ignoreCase = true) == true }
        if (length < 0 && isRadio) throw AudioCacheException("Live streams are not cached")
    }

    private fun copy(input: InputStream, part: File) {
        part.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                checkNotCancelled()
                if (count < 0) break
                total += count
                if (total > maxFileBytes) throw AudioCacheException(TOO_LARGE)
                output.write(buffer, 0, count)
            }
            if (total == 0L) throw AudioCacheException("The audio response is empty")
        }
    }

    private fun checkNotCancelled() {
        if (cancelled) throw AudioCacheException("Audio download was cancelled")
    }

    private companion object {
        const val TIMEOUT_MS = 30_000
        const val TOO_LARGE = "The audio file is too large to cache"

        /** Error and login pages, and HLS/DASH manifests, whose segments would not be cached. */
        val NOT_AUDIO = listOf("html", "json", "xml", "mpegurl")
    }
}
