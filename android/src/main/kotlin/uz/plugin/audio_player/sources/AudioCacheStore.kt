package uz.plugin.audio_player.sources

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A cache failure whose message never contains the URL or the headers, so it is safe to log. */
internal class AudioCacheException(message: String) : IOException(message)

/**
 * The files of the audio cache in [directory], kept under [maxTotalBytes]. A file that a player holds
 * ([acquireFresh] until [release]) is never evicted: the player may open it again at any time. Thread safe.
 */
internal class AudioCacheStore(private val directory: File, private val maxTotalBytes: Long) {
    /** How many sources hold each file, by file name. */
    private val holders = HashMap<String, Int>()

    /** The cached file for [key] when it exists and is younger than [maxAgeMs], otherwise `null`. */
    fun freshFile(key: String, maxAgeMs: Long): File? {
        val file = File(directory, key)
        val fresh = file.isFile && file.length() > 0 &&
            System.currentTimeMillis() - file.lastModified() < maxAgeMs
        return if (fresh) file else null
    }

    /** Like [freshFile], but also protects the file from eviction until [release]. */
    @Synchronized
    fun acquireFresh(key: String, maxAgeMs: Long): File? = freshFile(key, maxAgeMs)?.also {
        holders[key] = (holders[key] ?: 0) + 1
    }

    @Synchronized
    fun release(key: String) {
        val count = holders[key] ?: return
        if (count > 1) holders[key] = count - 1 else holders.remove(key)
    }

    /** Whether [bytes] more fit once every file that no player holds is evicted. */
    @Synchronized
    fun hasRoom(bytes: Long, key: String): Boolean {
        val held = files().filter { it.name != key && it.name in holders }
        return held.sumOf { it.length() } + bytes <= maxTotalBytes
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
        if (!hasRoom(part.length(), key)) throw AudioCacheException(FULL)
        makeRoom(part.length(), key)
        if (!part.renameTo(target)) throw AudioCacheException("Could not store the audio download")
        target.setLastModified(System.currentTimeMillis())
        return target
    }

    /**
     * Empties the cache at once by moving its files aside; [deleteTrash] then frees the space. Downloads must be
     * cancelled first, so that none commits afterwards. Returns whether the cache is empty.
     */
    @Synchronized
    fun clear(): Boolean {
        if (!directory.exists()) return true
        val trash = File(directory.parentFile, "${directory.name}$TRASH_INFIX${System.nanoTime()}")
        return directory.renameTo(trash) || directory.deleteRecursively()
    }

    /** Deletes what [clear] moved aside, now or in a killed process. Slow: call it on a background thread. */
    fun deleteTrash(): Boolean =
        directory.parentFile?.listFiles { file -> file.name.startsWith(directory.name + TRASH_INFIX) }.orEmpty()
            .map { it.deleteRecursively() }.all { it }

    private fun files(): List<File> = directory.listFiles().orEmpty().filterNot { it.name.endsWith(PART_SUFFIX) }

    private fun makeRoom(bytes: Long, key: String) {
        val staleBefore = System.currentTimeMillis() - STALE_PART_MS
        directory.listFiles().orEmpty()
            .filter { it.name.endsWith(PART_SUFFIX) && it.lastModified() < staleBefore }
            .forEach { it.delete() }
        val others = files().filter { it.name != key }
        var total = others.sumOf { it.length() } + bytes
        for (file in others.filter { it.name !in holders }.sortedBy { it.lastModified() }) {
            if (total <= maxTotalBytes) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }

    companion object {
        const val FULL = "The audio cache is full"
        private const val PART_SUFFIX = ".part"
        private const val TRASH_INFIX = ".trash-"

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
