package tv.own.owntv.core.live

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which playlist the user is watching right now, so background work can step out of its way.
 *
 * This exists because [OpenStreamRegistry] cannot answer the question, although it looks as though
 * it should. That register is the **connection budget** — Multiview tiles and recordings claim
 * against it because they have to ask "may I open one more?". Fullscreen playback never asks, so it
 * never claims, so `openOn(sourceId).total > 0` is false for the single most important case there
 * is. The background catalogue drain was gated on exactly that expression and consequently never
 * yielded once; a channel played for four minutes on the reference portal and the drain paged
 * straight through it.
 *
 * The engines in `:player-core` cannot raise this themselves — they are handed a URL and have no
 * notion of a `sourceId`. So it is the host's playback screen, which holds the row, that opens and
 * closes a session. That makes this one of core's assigned hooks, in the same family as
 * `CoreBuildInfo` and `CrashRecorder.diagnostics`: core owns the state and the meaning, the app
 * supplies the event.
 *
 * Deliberately separate from [OpenStreamRegistry] rather than folded into it. Widening that
 * register would mean fullscreen playback spending from a budget shared with recordings, which
 * would start refusing Multiview tiles the user is entitled to. Nothing here can affect Multiview
 * or recordings at all.
 *
 * Also deliberately not persisted, for the same reason the claim register is not: a session left
 * behind by a crash would hold a drain off forever.
 *
 * Sessions are counted per playlist, because more than one owner can hold the same one: on a phone
 * the live tuner and the film tuner each open and close their own, and a film handing over to a live
 * channel on the same playlist opens the live session before the film's is closed. A plain set lost
 * the playlist at that close, while the channel was still playing.
 */
class WatchSession {

    /** Open sessions per playlist; a playlist is watched while its count is above zero. */
    private val holds = HashMap<Long, Int>()

    private val _watching = MutableStateFlow<Set<Long>>(emptySet())

    /** The playlists currently on screen. A set, because Multiview can show several at once. */
    val watching: StateFlow<Set<Long>> = _watching.asStateFlow()

    /** The user started watching something from [sourceId]. Each open is ended by its own [close]. */
    fun open(sourceId: Long) {
        if (sourceId < 0) return
        synchronized(holds) {
            holds[sourceId] = (holds[sourceId] ?: 0) + 1
            _watching.value = holds.keys.toSet()
        }
        Log.i(TAG, "watch open sourceId=$sourceId watching=${_watching.value}")
    }

    /**
     * One session on [sourceId] ended; the playlist stays watched while another is still open. Safe to
     * call for a session that was never opened.
     */
    fun close(sourceId: Long) {
        synchronized(holds) {
            val left = (holds[sourceId] ?: 0) - 1
            if (left > 0) holds[sourceId] = left else holds.remove(sourceId)
            _watching.value = holds.keys.toSet()
        }
        Log.i(TAG, "watch close sourceId=$sourceId watching=${_watching.value}")
    }

    /**
     * Nothing is playing at all — what a player screen calls when it is torn down and cannot say
     * which source it held. Cheaper and safer than leaking a session.
     */
    fun closeAll() {
        synchronized(holds) {
            holds.clear()
            _watching.value = emptySet()
        }
    }

    fun isWatching(sourceId: Long): Boolean = sourceId in _watching.value

    /** Suspends until nothing is playing. */
    suspend fun awaitIdle() {
        _watching.first { it.isEmpty() }
    }

    /**
     * Suspends until nothing has played for [quietMs] in a row — how an automatic refresh waits out a
     * film. Not just [awaitIdle]: leaving the player to pick another channel closes the session for a
     * moment, and a refresh released in that gap would run on under the next channel.
     */
    suspend fun awaitQuiet(quietMs: Long) {
        while (true) {
            awaitIdle()
            // Idle now. It counts once it has stayed that way; playback inside the spell starts it over.
            withTimeoutOrNull(quietMs) { _watching.first { it.isNotEmpty() } } ?: return
        }
    }

    private companion object {
        const val TAG = "WatchSession"
    }
}
