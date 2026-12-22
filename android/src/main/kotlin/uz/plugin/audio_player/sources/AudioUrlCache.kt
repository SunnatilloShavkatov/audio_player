package uz.plugin.audio_player.sources

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.flutter.Log
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Disk cache for remote audio in `cacheDir/audio_player_url_cache/`: one file per URL and request headers. A file
 * older than the caller's max age is downloaded again and replaces the old one. Downloads run in the background, are
 * shared per file, and report back on the main thread. Used from the main thread only.
 */
internal object AudioUrlCache {
    private const val TAG = "AudioUrlCache"
    private const val DIRECTORY = "audio_player_url_cache"
    private const val MAX_PARALLEL_DOWNLOADS = 3
    private const val MAX_FILE_BYTES = 200L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 500L * 1024 * 1024

    private class Pending(val download: AudioDownload, val callbacks: MutableList<(File?, Exception?) -> Unit>)

    private val executor: ExecutorService = Executors.newFixedThreadPool(MAX_PARALLEL_DOWNLOADS)
    /** Closes sockets and deletes files. Separate, so that stalled downloads cannot delay [clear]. */
    private val cleanup: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, Pending>()
    private var store: AudioCacheStore? = null

    /**
     * The URI a cached progressive source should play: the fresh cached file, or else [url] itself while the file is
     * downloaded in the background for the next load. Non-http(s) URIs are returned unchanged. A returned cached file
     * is kept until [release] is called with the key passed to [onAcquired].
     */
    fun resolve(
        context: Context,
        url: String,
        headers: Map<String, String>?,
        maxAgeMs: Long,
        onAcquired: (String) -> Unit,
    ): Uri {
        val parsed = Uri.parse(url)
        if (parsed.scheme != "http" && parsed.scheme != "https") return parsed
        val key = AudioCacheStore.key(url, headers)
        storeFor(context).acquireFresh(key, maxAgeMs)?.let {
            onAcquired(key)
            return Uri.fromFile(it)
        }
        download(context, url, headers, maxAgeMs) { _, error ->
            // Never log the URL or a foreign exception's message: they can carry signatures and tokens.
            if (error != null) {
                val reason = (error as? AudioCacheException)?.message ?: error.javaClass.simpleName
                Log.w(TAG, "Background cache failed: $reason")
            }
        }
        return parsed
    }

    /** The source that got the cached file [key] from [resolve] no longer needs it. */
    fun release(key: String) {
        store?.release(key)
    }

    /** Makes sure a fresh copy of [url] is cached; [done] runs on the main thread with the file or the error. */
    fun download(
        context: Context,
        url: String,
        headers: Map<String, String>?,
        maxAgeMs: Long,
        done: (File?, Exception?) -> Unit,
    ) {
        val store = storeFor(context)
        val key = AudioCacheStore.key(url, headers)
        val fresh = store.freshFile(key, maxAgeMs)
        if (fresh != null) {
            done(fresh, null)
            return
        }
        pending[key]?.let {
            it.callbacks.add(done)
            return
        }
        val entry = Pending(AudioDownload(url, headers, key, store, MAX_FILE_BYTES), mutableListOf(done))
        pending[key] = entry
        executor.execute {
            var file: File? = null
            var error: Exception? = null
            try {
                file = entry.download.run()
            } catch (e: Exception) {
                error = e
            }
            mainHandler.post {
                // After clear() the key may already belong to a newer download.
                if (pending[key] === entry) {
                    pending.remove(key)
                    entry.callbacks.forEach { it(file, error) }
                }
            }
        }
    }

    /**
     * Cancels the running downloads, which then report an error, and empties the cache. [done] runs on the main thread
     * once the files are deleted, with whether that worked.
     */
    fun clear(context: Context, done: (Boolean) -> Unit) {
        val cancelled = pending.values.toList()
        pending.clear()
        cancelled.forEach { it.download.cancel() }
        val store = storeFor(context)
        val emptied = store.clear()
        cleanup.execute {
            val deleted = store.deleteTrash()
            mainHandler.post { done(emptied && deleted) }
        }
        cleanup.execute { cancelled.forEach { it.download.disconnect() } }
        val error = AudioCacheException("Audio download was cancelled")
        cancelled.forEach { entry -> entry.callbacks.forEach { it(null, error) } }
    }

    private fun storeFor(context: Context): AudioCacheStore =
        store ?: AudioCacheStore(File(context.cacheDir, DIRECTORY), MAX_TOTAL_BYTES).also { store = it }
}
