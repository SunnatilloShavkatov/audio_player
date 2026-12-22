package uz.plugin.audio_player.sources

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A cache failure whose message never contains the URL or the headers, so it is safe to log. */
internal class AudioCacheException(message: String) : IOException(message)

/**
 * The files of the audio cache in [directory], kept under [maxTotalBytes]. Files handed out for playback
 * ([markInUse]) are never evicted while the process lives: a player may open them again at any time. Thread safe.
 */
internal class AudioCacheStore(private val directory: File, private val maxTotalBytes: Long) {
    private val inUse = HashSet<String>()

    /** The cached file for [key] when it exists and is younger than [maxAgeMs], otherwise `null`. */
    fun freshFile(key: String, maxAgeMs: Long): File? {
        val file = File(directory, key)
        val fresh = file.isFile && file.length() > 0 &&
            System.currentTimeMillis() - file.lastModified() < maxAgeMs
        return if (fresh) file else null
    }

    @Synchronized
    fun markInUse(file: File) {
        inUse.add(file.name)
    }

    /** A new file to download into. Every download gets its own, so a cancelled one cannot corrupt the next. */
    @Synchronized
    fun createPart(key: String): File {
        directory.mkdirs()
        return File.createTempFile(key, PART_SUFFIX, directory)
    }

    /** Moves the finished [part] into the cache, unless [isCancelled], evicting the oldest files to make room. */
    @Synchronized
    fun commit(part: File, key: String, isCancelled: () -> Boolean): File {
        if (isCancelled()) throw AudioCacheException("Audio download was cancelled")
        val target = File(directory, key)
        if (!makeRoom(part.length(), target)) throw AudioCacheException("The audio cache is full")
        if (!part.renameTo(target)) throw AudioCacheException("Could not store the audio download")
        target.setLastModified(System.currentTimeMillis())
        return target
    }

    /** Deletes every file. Downloads must be cancelled first, so that none commits afterwards. */
    @Synchronized
    fun clear(): Boolean {
        inUse.clear()
        return directory.deleteRecursively()
    }

    private fun makeRoom(bytes: Long, target: File): Boolean {
        val (parts, files) = directory.listFiles().orEmpty().partition { it.name.endsWith(PART_SUFFIX) }
        val staleBefore = System.currentTimeMillis() - STALE_PART_MS
        parts.filter { it.lastModified() < staleBefore }.forEach { it.delete() }
        val others = files.filter { it != target }
        var total = others.sumOf { it.length() } + bytes
        for (file in others.filter { it.name !in inUse }.sortedBy { it.lastModified() }) {
            if (total <= maxTotalBytes) break
            val length = file.length()
            if (file.delete()) total -= length
        }
        return total <= maxTotalBytes
    }

    companion object {
        private const val PART_SUFFIX = ".part"

        /** A partial file untouched for this long was left by a killed process. */
        private const val STALE_PART_MS = 60 * 60 * 1000L

        /**
         * SHA-256 of the URL and the request headers, so a response fetched with one user's credentials is never
         * played for another. The user agent is left out: players add it to sources, `AudioCache.preload` does not.
         */
        fun key(url: String, headers: Map<String, String>?): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.toByteArray()
                digest.update("${bytes.size}:".toByteArray())
                digest.update(bytes)
            }
            add(url)
            headers.orEmpty().map { (name, value) -> name.lowercase() to value }
                .filter { it.first != "user-agent" }
                .sortedBy { it.first }
                .forEach { (name, value) ->
                    add(name)
                    add(value)
                }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
