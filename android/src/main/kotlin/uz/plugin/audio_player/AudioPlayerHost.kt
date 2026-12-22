package uz.plugin.audio_player

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.Log
import uz.plugin.audio_player.bridge.CallbackResult
import uz.plugin.audio_player.bridge.ErrorCode
import uz.plugin.audio_player.bridge.InvalidArgumentException
import uz.plugin.audio_player.bridge.JsonCodec
import uz.plugin.audio_player.bridge.PlayerCall
import uz.plugin.audio_player.bridge.PlayerEventSink
import uz.plugin.audio_player.bridge.PlayerResult
import uz.plugin.audio_player.bridge.optional
import uz.plugin.audio_player.bridge.optionalLong
import uz.plugin.audio_player.models.castToStringMap
import uz.plugin.audio_player.player.AudioPlayer
import uz.plugin.audio_player.sources.AudioUrlCache
import java.util.concurrent.ConcurrentHashMap

/**
 * The players of one attached Flutter engine, behind [AudioPlayerApi]. Players are used on the main thread only:
 * Dart already runs there (merged UI/platform thread), and calls from elsewhere are posted. Once [detach]ed, or
 * after [restart], the host delivers nothing more, so the events of a gone engine never reach a new one.
 */
internal class AudioPlayerHost(private val applicationContext: Context) {

    companion object {
        /** What Dart sends when it has no engine id (a background isolate); Flutter numbers engines from 1. */
        const val NO_ENGINE = 0L

        /** The host of every attached engine, by engine id. */
        private val hosts = ConcurrentHashMap<Long, AudioPlayerHost>()

        fun attach(engineId: Long, host: AudioPlayerHost) {
            hosts.put(engineId, host)?.detach()
        }

        /** Releases [host] and forgets it, unless another host already replaced it for [engineId]. */
        fun detach(engineId: Long, host: AudioPlayerHost) {
            hosts.remove(engineId, host)
            host.detach()
        }

        /**
         * The host of the calling engine. Without an engine id the only attached host is used; with several
         * attached, `null`, so a call never lands in another engine.
         */
        fun forEngine(engineId: Long): AudioPlayerHost? =
            if (engineId == NO_ENGINE) hosts.values.singleOrNull() else hosts[engineId]

        private val mainHandler = Handler(Looper.getMainLooper())

        private const val TAG = "AudioPlayerHost"

        private fun onMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
        }
    }

    @Volatile
    private var attached = true

    // Touched on the main thread only.
    private val players = HashMap<String, AudioPlayer>()

    /** The listener id of the isolate that created each player: its events go to that isolate only. */
    private val owners = HashMap<String, String>()

    /** Each isolate's listener, by listener id. */
    private val listeners = HashMap<String, AudioPlayerApi.PlaybackListener>()

    /** The listener id of the engine's root isolate. */
    private var rootListenerId: String? = null

    /**
     * Sets the listener [listenerId], or removes it (and frees its players) when [newListener] is null. A new
     * listener of the root isolate ([root]) means a hot restart replaced every isolate of the engine, so whatever
     * they left is released first.
     */
    fun setListener(root: Boolean, listenerId: String, newListener: AudioPlayerApi.PlaybackListener?) = onMain {
        if (!attached) return@onMain
        if (newListener == null) {
            listeners.remove(listenerId)
            disposeOwnedBy(listenerId, calledFromDeinit = true)
            if (rootListenerId == listenerId) rootListenerId = null
            return@onMain
        }
        if (root) {
            val previous = rootListenerId
            if (previous != null && previous != listenerId) reset()
            rootListenerId = listenerId
        }
        listeners[listenerId] = newListener
    }

    /** Runs a plugin-level call (`init`, `disposePlayer`, `disposeAllPlayers`). */
    fun call(method: String, request: String?, result: PlayerResult) {
        onMain {
            if (!attached) {
                result.error(ErrorCode.DETACHED, "No Flutter engine is attached", null)
                return@onMain
            }
            try {
                handleCall(PlayerCall(method, JsonCodec.decodeMap(request)), result)
            } catch (e: InvalidArgumentException) {
                result.error(ErrorCode.INVALID_ARGUMENT, e.message, null)
            } catch (e: Exception) {
                // Never let an exception escape into the engine: report it to Dart instead.
                Log.e(TAG, "Failed to handle $method", e)
                result.error(ErrorCode.GENERIC, e.message ?: e.toString(), null)
            }
        }
    }

    /** Runs a call on the player [playerId]. */
    fun callPlayer(playerId: String, method: String, request: String?, result: PlayerResult) {
        onMain {
            if (!attached) {
                result.error(ErrorCode.DETACHED, "No Flutter engine is attached", null)
                return@onMain
            }
            val player = players[playerId]
            if (player == null) {
                result.error(ErrorCode.GENERIC, "Platform player $playerId does not exist", null)
                return@onMain
            }
            try {
                player.handleCall(PlayerCall(method, JsonCodec.decodeMap(request)), result)
            } catch (e: InvalidArgumentException) {
                result.error(ErrorCode.INVALID_ARGUMENT, e.message, null)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to handle $method", e)
                result.error(ErrorCode.GENERIC, e.message ?: e.toString(), null)
            }
        }
    }

    private fun handleCall(call: PlayerCall, result: PlayerResult) {
        when (call.method) {
            "init" -> init(call, result)
            "disposePlayer" -> {
                call.arguments.optional<String>("id")?.let {
                    owners.remove(it)
                    players.remove(it)?.dispose(calledFromDeinit = false)
                }
                result.success(emptyMap<String, Any?>())
            }
            "disposeAllPlayers" -> {
                // Only the calling isolate's players; a request without a listener id frees them all.
                val listenerId = call.arguments.optional<String>("listenerId")
                if (listenerId == null) dispose(calledFromDeinit = false) else disposeOwnedBy(listenerId, false)
                result.success(emptyMap<String, Any?>())
            }
            "cacheAudio" -> cacheAudio(call, result)
            "clearAudioCache" -> {
                AudioUrlCache.clear(applicationContext) { deleted ->
                    if (!attached) return@clear
                    if (deleted) {
                        result.success(emptyMap<String, Any?>())
                    } else {
                        result.error(ErrorCode.GENERIC, "Could not delete the audio cache", null)
                    }
                }
            }
            else -> result.error(ErrorCode.UNIMPLEMENTED, "Unknown method ${call.method}", null)
        }
    }

    private fun cacheAudio(call: PlayerCall, result: PlayerResult) {
        val uri = call.arguments.optional<String>("uri")
        val maxAgeMs = call.arguments.optionalLong("maxAgeMs")
        if (uri == null || maxAgeMs == null) {
            result.error(ErrorCode.INVALID_ARGUMENT, "Missing uri or maxAgeMs", null)
            return
        }
        val headers = castToStringMap(call.arguments["headers"] as Map<*, *>?)
        AudioUrlCache.download(applicationContext, uri, headers, maxAgeMs) { file, error ->
            if (!attached) return@download
            if (file != null) {
                result.success(mapOf("path" to file.path))
            } else {
                result.error(ErrorCode.GENERIC, error?.message ?: "Audio download failed", null)
            }
        }
    }

    private fun init(call: PlayerCall, result: PlayerResult) {
        val id = call.arguments.optional<String>("id")
        if (id == null) {
            result.error(ErrorCode.INVALID_ARGUMENT, "Missing player id", null)
            return
        }
        if (players.containsKey(id)) {
            result.error(ErrorCode.GENERIC, "Platform player $id already exists", null)
            return
        }
        val owner = call.arguments.optional<String>("listenerId") ?: ""
        owners[id] = owner
        players[id] = AudioPlayer(
            applicationContext,
            EventSink(id, owner),
            call.arguments.optional<Map<*, *>>("audioLoadConfiguration"),
            call.arguments.optional<List<Any?>>("androidAudioEffects") ?: emptyList(),
            call.arguments.optional<Map<*, *>>("androidAudioOffloadPreferences"),
            call.arguments.optional<Boolean>("androidOffloadSchedulingEnabled"),
            call.arguments.optional<Boolean>("useLazyPreparation") ?: true,
            call.arguments.optional<Boolean>("handleInterruptions") ?: true,
        )
        result.success(emptyMap<String, Any?>())
    }

    /**
     * Disposes every player. [calledFromDeinit] is true while the FlutterEngine is being destroyed or restarted,
     * when nothing may be sent; explicit disposal from Dart passes false.
     */
    fun dispose(calledFromDeinit: Boolean) {
        for (player in players.values.toList()) {
            // One failing player must not keep the others alive.
            try {
                player.dispose(calledFromDeinit)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Failed to dispose a player", e)
            }
        }
        players.clear()
        owners.clear()
    }

    /** Disposes the players the isolate [listenerId] created. */
    private fun disposeOwnedBy(listenerId: String, calledFromDeinit: Boolean) {
        val owned = owners.filterValues { it == listenerId }.keys.toList()
        for (id in owned) {
            owners.remove(id)
            try {
                players.remove(id)?.dispose(calledFromDeinit)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Failed to dispose a player", e)
            }
        }
    }

    /** Every isolate of the engine is gone: release all players and forget all listeners. Main thread only. */
    private fun reset() {
        listeners.clear()
        rootListenerId = null
        dispose(calledFromDeinit = true)
    }

    /** The engine restarts (hot restart): the Dart side is gone, so release the players and forget its listeners. */
    fun restart() = onMain { reset() }

    /** The engine is destroyed: release the players, and nothing is delivered or answered from now on. */
    fun detach() {
        attached = false
        onMain { reset() }
    }

    /** What one player reports to Dart: to the listener of its [owner] isolate, while the host is attached. */
    private inner class EventSink(private val playerId: String, private val owner: String) : PlayerEventSink {
        @Volatile
        private var closed = false

        override fun playbackEvent(event: Map<String, Any?>) =
            deliver { it.onPlaybackEvent(playerId, JsonCodec.encode(event)) }

        override fun playbackError(code: String, message: String?, details: Any?) =
            deliver { it.onPlaybackError(playerId, code, message, JsonCodec.encodeDetails(details)) }

        override fun playerData(data: Map<String, Any?>) =
            deliver { it.onPlayerData(playerId, JsonCodec.encode(data)) }

        override fun close() {
            closed = true
        }

        private inline fun deliver(send: (AudioPlayerApi.PlaybackListener) -> Unit) {
            if (!attached || closed) return
            val target = listeners[owner] ?: return
            try {
                send(target)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to deliver an event", e)
            }
        }
    }
}
