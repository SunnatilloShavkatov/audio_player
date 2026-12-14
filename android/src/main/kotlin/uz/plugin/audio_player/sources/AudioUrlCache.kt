package uz.plugin.audio_player.sources

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.flutter.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Disk cache for remote audio in `cacheDir/audio_player_url_cache/`: one file per URL (SHA-256 of the URL plus its
 * extension). A file older than the caller's max age is downloaded again and replaces the old one. Downloads run on
 * one background thread, are shared per URL, and report back on the main thread.
 */
internal object AudioUrlCache {
    private const val TAG = "AudioUrlCache"
    private const val DIRECTORY = "audio_player_url_cache"
    private const val TIMEOUT_MS = 30_000

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Callbacks waiting for a download, by URL. Touched on the main thread only. */
    private val pending = HashMap<String, MutableList<(File?, Exception?) -> Unit>>()

    /** The cached file for [url] when it exists and is younger than [maxAgeMs], otherwise `null`. */
    fun freshFile(context: Context, url: String, maxAgeMs: Long): File? {
        val file = fileFor(context, url)
        val fresh = file.isFile && file.length() > 0 &&
            System.currentTimeMillis() - file.lastModified() < maxAgeMs
        return if (fresh) file else null
    }

    /**
     * The URI a cached progressive source should play: the fresh cached file, or else [url] itself while the file is
     * downloaded in the background for the next load. Non-http(s) URIs are returned unchanged.
     */
    fun resolve(context: Context, url: String, headers: Map<String, String>?, maxAgeMs: Long): Uri {
        val parsed = Uri.parse(url)
        if (parsed.scheme != "http" && parsed.scheme != "https") return parsed
        freshFile(context, url, maxAgeMs)?.let { return Uri.fromFile(it) }
        download(context, url, headers, maxAgeMs) { _, error ->
            if (error != null) Log.w(TAG, "Background cache of $url failed: ${error.message}")
        }
        return parsed
    }

    /** Makes sure a fresh copy of [url] is cached; [done] runs on the main thread with the file or the error. */
    fun download(
        context: Context,
        url: String,
        headers: Map<String, String>?,
        maxAgeMs: Long,
        done: (File?, Exception?) -> Unit,
    ) {
        val fresh = freshFile(context, url, maxAgeMs)
        if (fresh != null) {
            done(fresh, null)
            return
        }
        val waiting = pending[url]
        if (waiting != null) {
            waiting.add(done)
            return
        }
        pending[url] = mutableListOf(done)
        val target = fileFor(context, url)
        executor.execute {
            var file: File? = null
            var error: Exception? = null
            try {
                file = fetch(url, headers, target)
            } catch (e: Exception) {
                error = e
            }
            mainHandler.post {
                pending.remove(url)?.forEach { it(file, error) }
            }
        }
    }

    /** Deletes every cached file. */
    fun clear(context: Context) {
        executor.execute { directory(context).deleteRecursively() }
    }

    private fun fetch(url: String, headers: Map<String, String>?, target: File): File {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            headers?.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Audio download failed with HTTP $status")
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            try {
                connection.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
                if (!part.renameTo(target)) throw IOException("Could not move the download to ${target.path}")
            } finally {
                part.delete()
            }
            target.setLastModified(System.currentTimeMillis())
            return target
        } finally {
            connection.disconnect()
        }
    }

    private fun directory(context: Context) = File(context.cacheDir, DIRECTORY)

    private fun fileFor(context: Context, url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) }
        val extension = Uri.parse(url).lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase()
        val suffix = if (extension.length in 1..5 && extension.all { it.isLetterOrDigit() }) ".$extension" else ""
        return File(directory(context), name + suffix)
    }
}
