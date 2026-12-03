package tv.own.owntv.player

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.playStreamUrl
import tv.own.owntv.core.database.entity.resolveStreamUrl
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.core.player.EnginePreference
import tv.own.owntv.core.player.ForceMpvStore
import tv.own.owntv.core.player.enginePinKey
import tv.own.owntv.core.settings.LiveBuffer
import tv.own.owntv.core.settings.LiveLatency
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.timeshift.TimeshiftDownloader
import tv.own.owntv.core.timeshift.TimeshiftManager
import tv.own.owntv.core.timeshift.TimeshiftServer
import tv.own.owntv.core.timeshift.TimeshiftSession

/**
 * One live channel from "tune" to "playing" or "gave up", for both apps.
 *
 * This is the orchestration the television's `LiveViewModel` and the phone's `LiveTuner` each carried
 * in their own ~600 lines, and which had drifted apart: engine routing ([LiveRouting]), the fallback
 * [LiveLadder] and its "Give up after" alarm, the ExoPlayer ⇄ mpv handover with its decoder-release
 * wait, the Prefer-HLS `.ts` rung, HLS-redirect learning, the Stalker reconnect link and the
 * per-playlist overrides. Each app now keeps only presentation — which channel is on screen, the HUD,
 * history, casting.
 *
 * **Every tune is one job, and a newer one cancels it** ([launch]). Two quick picks can no longer
 * finish in the wrong order, and a catch-up started while a live tune is still resolving is not then
 * overtaken by it.
 *
 * Everything is main-thread: [scope] must be a Main-dispatched scope, as the engines require.
 */
class LiveTuneController(
    private val scope: CoroutineScope,
    private val engines: LiveEngines,
    private val host: Host,
) {

    /** What the controller needs from outside the engines. [CoreHost] is the one both apps use. */
    interface Host {
        suspend fun sourceOf(sourceId: Long): SourceEntity?
        /** A Stalker playlist stores a portal command, minted into a URL per play. */
        fun needsResolve(source: SourceEntity?): Boolean
        suspend fun resolve(source: SourceEntity, cmd: String): String?
        /** true = pinned to mpv, false = pinned to ExoPlayer, null = follow the setting. */
        suspend fun enginePin(channel: ChannelEntity): Boolean?
        suspend fun pin(channel: ChannelEntity, onMpv: Boolean)
        suspend fun globalPreference(): EnginePreference
        /** Settings → "Give up on a channel after", in seconds; 0 is Never. */
        suspend fun globalBudgetSecs(): Int
        fun meta(channel: ChannelEntity): MediaMeta
        /** Mirror a ladder decision into the user-visible playback error log. */
        fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String)
        fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()
        /** An engine has just taken the stream (the phone publishes its media session here). */
        fun onEngineStarted() {}
        /** A handover is re-opening the channel at its live edge, so any rewind is over. */
        fun onBackToLiveEdge() {}
        /** The saved-copy buffers; null where there are none (tests). */
        val timeshift: TimeshiftManager? get() = null
        /** Settings → the window in minutes while local timeshift is on; null while it is off. */
        suspend fun timeshiftWindowMinutes(): Int? = null
        /** Settings → what coming back to a kept copy does ("Continue where you left off?"). */
        suspend fun timeshiftResumeMode(): SettingsRepository.ResumeMode = SettingsRepository.ResumeMode.ASK
        /** Settings → Maximum video quality, for the variant a buffer saves; null for none. */
        suspend fun maxVideoHeight(): Int? = null
        /** A download is using the only stream [sourceId] allows, so the preview pane must not take it. */
        fun downloadHoldsOnlyStream(sourceId: Long): Boolean = false
    }

    /**
     * The channel on screen is playing from its saved copy ([session]: how far back it reaches, its
     * gaps; [timeshiftWatchingWallMs]: what is on screen). [resumeAtWallMs] is set when the user came back
     * to a channel they had left: where they were, for "Resume from buffer / Go live".
     */
    class LocalTimeshift(
        val session: TimeshiftSession,
        val resumeAtWallMs: Long?,
    )

    private val _liveOnExo = MutableStateFlow(false)

    /**
     * Whether live is on ExoPlayer right now — false is mpv. The *actual* engine rather than the pin:
     * an automatic handover leaves a channel on mpv while still unpinned.
     */
    val liveOnExo: StateFlow<Boolean> = _liveOnExo.asStateFlow()

    private val _previewBlocked = MutableStateFlow(false)

    /** True while the preview pane is held back because its panel allows one stream and mpv — or a
     *  download — has it. */
    val previewBlockedSingleSession: StateFlow<Boolean> = _previewBlocked.asStateFlow()

    private val recall = ChannelRecall()

    private var ts: TimeshiftSession? = null
    /** The piece the engine's stream starts at; null is the live edge. */
    private var tsFromIndex: Long? = null
    private var tsRequest: LiveRequest? = null
    private var tsWindowSec = 0
    private val _localTimeshift = MutableStateFlow<LocalTimeshift?>(null)

    /** Non-null while the channel plays from its saved copy (see [LocalTimeshift]). */
    val localTimeshift: StateFlow<LocalTimeshift?> = _localTimeshift.asStateFlow()

    init {
        host.timeshift?.let { manager ->
            scope.launch {
                manager.gaveUp.collect { (token, why) -> if (ts?.token == token) onTimeshiftLost(why) }
            }
        }
    }

    /** The channel watched before the one on screen — the "previous channel" key's target. The app
     *  still vets it (profile, playlists, adult filter) before tuning it. */
    val previousChannel: StateFlow<ChannelEntity?> = recall.previous

    /** A channel the user is watching that did not go through [start] — the phone's cast hand-off, where
     *  the receiver plays it. Without this, casting would leave "previous channel" pointing at the past. */
    fun noteWatched(channel: ChannelEntity) = recall.onWatched(channel)

    /** The channel this controller is tuning or playing full-screen; null when it is not driving one. */
    private var current: ChannelEntity? = null

    private val ladder = LiveLadder()

    init {
        // A slideshow on ExoPlayer goes to mpv while this tune still has an mpv rung; with none ("ExoPlayer
        // only", or mpv already tried) the moving picture is kept rather than replaced by an error.
        engines.setSlideshowHandOff {
            current?.let { !ladder.owns(it.streamUrl) || ladder.hasUntried(onMpv = true) } ?: true
        }
    }

    private var armedBudgetMs: Long = LiveLadder.NO_BUDGET

    /**
     * The channel whose ExoPlayer rung is the explicit `.ts` one. Keyed by channel, not a bare flag: the
     * preview tunes through [exoUrlFor] too, so a flag left set by one channel's TS rung would send every
     * other channel's preview to `.ts` until the next tune.
     */
    private var forceTsFor: String? = null

    /** The Stalker command whose minted URL ExoPlayer holds, so a re-focus or a promote can tell "same
     *  channel" without minting again — the engine's own URL is the minted link, not the command. */
    private var exoStalkerCmd: String? = null

    /** The channel whose stream this controller last gave ExoPlayer. A promotion needs it as well as the
     *  URL: two playlist entries can share a URL and differ in headers, User-Agent and saved zoom. */
    private var exoChannelId: Long? = null

    /** Whether ExoPlayer holds [channel]'s stream in a state worth promoting (not failed). */
    private fun exoHolds(channel: ChannelEntity): Boolean = exoChannelId == channel.id && !engines.exoFailed

    private fun exoPlay(channel: ChannelEntity, url: String, muted: Boolean, request: LiveRequest) {
        exoChannelId = channel.id
        engines.exoPlay(url, muted, request)
    }

    /** When this controller last stopped ExoPlayer, for [awaitExoRelease]. */
    private var exoStoppedAtMs: Long? = null

    /**
     * Which tune is in charge. Bumped by everything that ends one — a new tune, the engine button, leaving
     * full screen, a stop, the app being hidden — and compared after every wait, so a step resuming after
     * its tune was replaced does nothing. Comparing the channel was not enough: the engine button and the
     * app's return keep the channel and replace the tune.
     */
    private var tuneToken = 0

    /** The app is hidden (television only, see [onHidden]): nothing may open an engine until [onVisible]. */
    private var hidden = false

    /** The full-screen channel to tune again when the app is visible again. */
    private var retuneOnVisible: ChannelEntity? = null

    /** This tune has already offered a channel mpv lost after playing to ExoPlayer (see [watchMpv]). */
    private var mpvHandedBack = false

    /** ExoPlayer has shown this tune's channel. */
    private var exoOpened = false

    /** This tune has already offered a channel ExoPlayer lost after playing to mpv (see [advance]). */
    private var exoHandedOn = false

    /** The channel on screen has shown a picture since the user picked it; null when not (see [retuneLater]). */
    private var playedChannelId: Long? = null

    /** When it last showed one, on [Host.nowMs]; cleared by each re-tune decision, which reads it. */
    private var openedAtMs: Long? = null

    /** The pause before the next automatic re-tune; it doubles while re-tunes bring no lasting picture back. */
    private var retunePauseMs = RETUNE_FIRST_PAUSE_MS

    private var tuneJob: Job? = null
    private var previewJob: Job? = null
    private var exoResolveJob: Job? = null
    private var exoWatchJob: Job? = null
    private var mpvOutcomeJob: Job? = null
    private var mpvHandoffJob: Job? = null
    private var exoHandoffJob: Job? = null
    private var deadlineJob: Job? = null
    private var retuneJob: Job? = null

    // --- Entry points -----------------------------------------------------------------------------

    /**
     * Run [block] as the one tune in flight, cancelling whichever was running. Every playback-changing
     * entry point of an app goes through here — a tune, a catch-up, a retune at the live edge — so the
     * last thing asked for is the thing that happens.
     *
     * The tune being replaced loses its watchers and its "Give up after" alarm here, at once, not when
     * [block] gets to [start]: in between (the playlist lookup, a zap's delay) they could still climb its
     * ladder or give up on the channel the user is leaving. A [block] that then refuses the new channel
     * leaves the old one playing, without a ladder.
     */
    fun launch(block: suspend LiveTuneController.() -> Unit): Job = launchTune { block() }

    /** [launch], with the [tuneToken] it took passed to [block]. */
    private fun launchTune(block: suspend LiveTuneController.(token: Int) -> Unit): Job {
        tuneJob?.cancel()
        cancelLadderJobs()
        val token = ++tuneToken
        return scope.launch { block(token) }.also { tuneJob = it }
    }

    /** Tune [channel] full-screen, as the one tune in flight. */
    fun tune(channel: ChannelEntity): Job = launch { start(channel, host.sourceOf(channel.sourceId)) }

    /**
     * Route [channel], arm its ladder and start the first engine. Called from inside [launch].
     *
     * [resolved] is a URL already minted for a Stalker channel by this tune (the phone mints one before
     * offering the channel to a cast receiver): minting ends the portal's previous session, so the first
     * rung reuses it and only later rungs mint again.
     */
    suspend fun start(channel: ChannelEntity, source: SourceEntity?, resolved: String? = null) {
        previewJob?.cancel()
        cancelLadderJobs()
        val token = ++tuneToken
        current = channel
        // Another channel, or this one picked again after leaving it: whether it played before, and how
        // often it was re-tuned, says nothing here.
        if (playedChannelId != channel.id) {
            playedChannelId = null
            openedAtMs = null
            retunePauseMs = RETUNE_FIRST_PAUSE_MS
        }
        if (hidden) {
            // A tune asked for behind the launcher (a delayed zap landing): it would play there. The
            // return tunes it.
            retuneOnVisible = channel
            engineLog("tune '${channel.name}' while the app is hidden — it opens on return")
            return
        }
        recall.onWatched(channel)
        _previewBlocked.value = false
        // What earlier runs learned about the panels decides the route; a tune at launch waits for it.
        LiveStreamQuirks.awaitPersisted()
        val setting = source?.liveEnginePreference
            ?.let { name -> EnginePreference.entries.firstOrNull { it.name == name } }
            ?: host.globalPreference()
        val route = LiveRouting.decide(
            setting = setting,
            pin = host.enginePin(channel),
            drmProtected = channel.drmConfig != null,
            panelRefusesSegments = panelRefusesSegments(channel, source),
            untrustedCertificate = panelCertificateUntrusted(channel, source),
        )
        engineLog("tune '${channel.name}' -> ${route.why} [${route.preference.name}]")
        // "Give up after" counts from here: the wait for a saved copy's first data is part of the tune.
        var startedAtMs = host.nowMs()
        if (openTimeshift(channel, source, resolved) == TimeshiftStart.FAILED) {
            startedAtMs = budgetStartAfterFailedCopy(startedAtMs, host.nowMs(), budgetMsFor(source))
        }
        arm(channel, source, route.preference, token, startedAtMs)
        when {
            route.onMpv -> startOnMpv(channel, source, route.why, token, resolved = resolved)
            // The preview already found that ExoPlayer can't open this channel. Promoting it put the
            // preview's error on screen for ~1 s while the ladder moved on to mpv: go there directly.
            // Only when the ladder has somewhere to go — with ExoPlayer the only rung, giving up at once
            // would put the error on mpv's surface; ExoPlayer opens it again instead.
            previewedChannelId == channel.id && engines.exoFailed &&
                (ladder.hasUntried(onMpv = true) || ladder.hasUntried(onMpv = false)) -> {
                engineLog("'${channel.name}' — its ExoPlayer preview had already failed; trying the next engine")
                advance(channel, source, HandOver("the ExoPlayer preview had already failed"), token, aboutFormat = false)
            }
            else -> startOnExo(channel, source, token, resolved)
        }
    }

    /** The channel the preview pane last asked ExoPlayer for (see [expectPromotion]). */
    private var previewedChannelId: Long? = null

    /** The pane's last [preview] and its mute, to open it again directly when its saved copy is lost. */
    private var lastPreview: Pair<ChannelEntity, Boolean>? = null

    /**
     * The user is opening [channel] full screen. When ExoPlayer is already previewing it, say so at once,
     * before the full-screen player is first drawn: it then shows ExoPlayer's surface from the start
     * instead of building mpv's and swapping it out when [start] gets there. Measured on a 4K channel:
     * ~4 s of black on opening, with the engine pill reading "MPV" meanwhile. [start] still decides the
     * engine, and turns this off again if that is mpv.
     */
    fun expectPromotion(channel: ChannelEntity) {
        if (previewedChannelId == channel.id && engines.exoUrl != null && !engines.exoFailed) _liveOnExo.value = true
    }

    /**
     * The HUD's engine button: flip the channel on screen between the two engines and pin the choice.
     *
     * For THIS tune the ladder is armed "only" on the engine the user just named — bouncing them off it
     * seconds later makes the control look broken. The next tune of the channel reads the pin and gets
     * the full ladder back. The app refuses first while a catch-up or a rewind is on screen.
     */
    fun toggleEngine() {
        val channel = current ?: return
        // A protected channel has only one engine that can obtain its key.
        if (channel.drmConfig != null) return
        val goToMpv = _liveOnExo.value
        // On a saved copy the other engine continues at the moment on screen, not at the live edge.
        ts?.let { session ->
            if (behindLive()) timeshiftWatchingWallMs()?.let { tsFromIndex = session.pieceAt(it) }
        }
        engineLog("engine toggle '${channel.name}' -> ${if (goToMpv) "mpv" else "exoplayer"}")
        // [launchTune] cancels an automatic hand-over still inside its release wait, which would otherwise
        // start its engine after this one starts the other: two engines on one channel.
        launchTune { token ->
            host.pin(channel, goToMpv)
            val source = host.sourceOf(channel.sourceId)
            arm(channel, source, EnginePreference.onlyOn(goToMpv), token)
            if (goToMpv) startOnMpv(channel, source, "user chose compatibility mode", token)
            else switchToExo(channel, source, token)
        }
    }

    /**
     * The television's preview pane: play [channel] on ExoPlayer, muted or not, with no ladder.
     *
     * Never while a channel is full screen, on either engine — a late preview would re-mute the
     * full-screen stream, or (on mpv) park its saved copy, open ExoPlayer beside it and take its Stalker
     * reconnect link. On a one-session panel a preview while mpv plays would lock the user's own stream
     * out, so the pane stays silent and [previewBlockedSingleSession] says why.
     */
    fun preview(channel: ChannelEntity, muted: Boolean) {
        if (current != null) return
        lastPreview = channel to muted
        if (_liveOnExo.value) {
            // An [expectPromotion] no tune followed (an external player, a refused channel): the pane is
            // still the pane, and must not stay frozen on the last channel.
            _liveOnExo.value = false
        }
        previewedChannelId = channel.id
        ts?.let { session ->
            // The pane already shows this channel from its saved copy (Back from full screen): it keeps
            // saving, because the user has not left the channel.
            if (session.channelKey == timeshiftKey(channel) && TimeshiftServer.isLocal(engines.exoUrl) && !engines.exoFailed) {
                previewJob?.cancel()
                engines.exoSetMuted(muted)
                return
            }
            // Browsing to another channel is leaving this one.
            parkTimeshift()
        }
        previewJob?.cancel()
        previewJob = scope.launch {
            LiveStreamQuirks.awaitPersisted()
            val source = host.sourceOf(channel.sourceId)
            if (host.needsResolve(source)) {
                if (exoStalkerCmd == channel.streamUrl && exoHolds(channel)) {
                    engines.exoSetMuted(muted)
                    return@launch
                }
                // Before minting, not after: a new link ends the portal's current session, which may be
                // the stream mpv or a download is playing.
                if (blockedBeforeMint(channel, source)) return@launch
                val url = host.resolve(source!!, channel.streamUrl) ?: return@launch
                if (_liveOnExo.value || current != null) return@launch // went full screen while resolving
                if (blockedBySingleSession(url, channel)) return@launch
                exoStalkerCmd = channel.streamUrl
                setReconnect(channel, source)
                exoPlay(channel, url, muted, request(channel, source))
                return@launch
            }
            val url = exoUrlFor(channel, source)
            if (blockedBySingleSession(url, channel)) return@launch
            if (engines.exoUrl == url && exoHolds(channel)) {
                engines.exoSetMuted(muted) // already previewing it (a re-focus) — just re-apply the mute
                return@launch
            }
            exoStalkerCmd = null
            setReconnect(null, null)
            exoPlay(channel, url, muted, request(channel, source))
        }
    }

    /**
     * Tune [channel] into a Multiview tile's own [engine] — same URL, headers, overrides and Stalker
     * minting as a full-screen tune, so the grid can never drift from it. No ladder: a tile that fails
     * shows its failure.
     */
    suspend fun playTile(engine: LivePreviewEngine, channel: ChannelEntity, muted: Boolean) {
        LiveStreamQuirks.awaitPersisted()
        val source = host.sourceOf(channel.sourceId)
        val url = if (host.needsResolve(source)) {
            host.resolve(source!!, channel.streamUrl) ?: run {
                engine.abandon("'${channel.name}': the portal gave no link for it")
                return
            }
        } else {
            exoUrlFor(channel, source)
        }
        engine.play(url, muted, request(channel, source))
    }

    /**
     * Stop driving the channel but leave the stream playing — leaving full-screen for the Live screen,
     * where the pane re-takes ExoPlayer as a preview. Watchers and the alarm stand down: a preview has
     * no ladder.
     */
    fun detach() {
        tuneJob?.cancel()
        cancelLadderJobs()
        tuneToken++
        current = null
        playedChannelId = null // opening it again is a new pick (see [retuneLater])
        _liveOnExo.value = false
    }

    /** Stop ExoPlayer (the preview, or a detached stream) without touching mpv. */
    fun stopExo() {
        previewJob?.cancel()
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        exoStalkerCmd = null
        setReconnect(null, null)
        stopExoEngine()
    }

    /** Cancel the tune in flight, from outside [launch]. */
    fun cancelTune() {
        tuneJob?.cancel()
    }

    /**
     * Give playback to mpv for something that is not the live stream — a catch-up programme, a rewind
     * into the archive, a film. ExoPlayer lets go of its connection and decoder first, or the live
     * stream plays on underneath with a second sound. The whole ladder goes too: an alarm left armed
     * would stop a replay that plays perfectly well.
     *
     * Does not cancel the tune in flight, because a catch-up calls this from inside its own [launch] —
     * which is what cancels a live tune still resolving, so it cannot start over the archive. A caller
     * outside [launch] uses [cancelTune] first.
     */
    fun releaseForArchive() {
        parkTimeshift()
        cancelLadderJobs()
        tuneToken++
        current = null
        playedChannelId = null // back to live is a new pick (see [retuneLater])
        _liveOnExo.value = false
        stopExo()
    }

    /** Stop before a remote player opens the same account. Both release waits are bounded. */
    suspend fun stopForHandoff() {
        cancelTune()
        releaseForArchive()
        host.timeshift?.watching(null)
        engines.mpvStopAndAwaitRelease()
        awaitExoRelease()
    }

    /** Stop everything: both engines, every watcher. */
    fun stop() {
        cancelTune()
        releaseForArchive()
        engines.mpvStop()
        host.timeshift?.watching(null)
    }

    /**
     * Television: the app is hidden (Home, the screensaver, the set switched off) and [PlaybackEngines] is
     * freeing every engine. The tune in flight and every ladder job stand down — left running, a watcher
     * that saw its engine stop would climb to the next rung and start it behind the launcher. A full-screen
     * channel stays [current] and its saved copy is parked, so [onVisible] opens it again (and offers
     * Resume). Returns whether there is such a channel: its engine then needs no restore of its own.
     */
    fun onHidden(): Boolean {
        if (!hidden) {
            hidden = true
            tuneJob?.cancel()
            previewJob?.cancel()
            cancelLadderJobs()
            tuneToken++
            retuneOnVisible = current
            current?.let { channel ->
                parkTimeshift()
                engineLog("app hidden — '${channel.name}' stopped, it opens again on return")
            }
        }
        return retuneOnVisible != null
    }

    /**
     * Television: visible again, after the relock check — a channel it sealed was stopped, which cleared
     * [current], so it does not come back. Tunes the full-screen channel [onHidden] left, at its live edge
     * or its saved copy.
     */
    fun onVisible() {
        if (!hidden) return
        hidden = false
        val channel = retuneOnVisible ?: return
        retuneOnVisible = null
        if (current?.id != channel.id) return
        host.onBackToLiveEdge()
        tune(channel)
    }

    /** Television: forget what [onVisible] would bring back — see [PlaybackEngines.discardBackgroundRestore].
     *  That caller sends no [onVisible] (the app never left the screen), so the hidden state ends here too. */
    fun discardBackgroundRestore() {
        hidden = false
        retuneOnVisible = null
    }

    // --- Local timeshift ---------------------------------------------------------------------

    /**
     * Show the saved copy from wall-clock instant [wallMs], or from the live edge when null. The engine
     * on screen re-opens the copy at the piece holding that instant — the same "open the stream at a
     * point" a catch-up rewind does. No-op while the channel is not playing from a copy.
     */
    fun seekTimeshift(wallMs: Long?) {
        val session = ts ?: return
        val request = tsRequest ?: return
        val channel = current ?: return
        tsFromIndex = if (wallMs == null) null else session.pieceAt(wallMs) ?: return
        publishTimeshift(resumeAtWallMs = null)
        val url = localUrl() ?: return
        if (_liveOnExo.value) exoPlay(channel, url, muted = false, request) else engines.mpvPlay(url, request)
    }

    /**
     * The channel's saved copy as a rewind source for [tv.own.owntv.core.live.LiveTimeshift]: the
     * apps' existing rewind bar, counter, "Go back to…" list and "Go to live" work on it unchanged.
     */
    val localRewind: tv.own.owntv.core.live.LiveTimeshift.Local = object : tv.own.owntv.core.live.LiveTimeshift.Local {
        override fun windowSec(ch: ChannelEntity): Int? =
            ts?.takeIf { it.channelKey == timeshiftKey(ch) && current?.id == ch.id }?.let { tsWindowSec }
        override fun depthSec(): Int {
            val session = ts ?: return 0
            val oldest = session.oldestWallMs() ?: return 0
            val edge = session.playableEdgeWallMs() ?: return 0
            return ((edge - oldest) / 1000).toInt().coerceAtLeast(0)
        }
        override fun watchingWallMs(): Long? = if (current == null) null else timeshiftWatchingWallMs()
        override fun liveEdgeWallMs(): Long? = ts?.playableEdgeWallMs()
        override fun seek(wallMs: Long?) = seekTimeshift(wallMs)
    }

    /** The "Resume from buffer / Go live" question has been answered (or ignored). */
    fun dismissResumeOffer() = publishTimeshift(resumeAtWallMs = null)

    /** The wall-clock spans the saved copy has no picture for (the connection dropped); empty without a copy. */
    fun localGaps(): List<LongRange> = ts?.gaps().orEmpty()

    /** What is on screen on the wall clock, while playing from a copy. */
    fun timeshiftWatchingWallMs(): Long? {
        val session = ts ?: return null
        return session.readingFromWallMs?.plus(engines.positionMs(_liveOnExo.value))
    }

    /**
     * Start (or wake, or keep) [channel]'s saved copy when local timeshift applies: Settings on, a live
     * channel with no provider archive (catch-up channels rewind into that instead), not protected. The
     * buffer is the only connection to the provider from here on, so nothing of ours may still hold the
     * channel when it connects. When the copy does not apply, or was tried and could not start, the
     * channel plays the ordinary way.
     */
    private suspend fun openTimeshift(channel: ChannelEntity, source: SourceEntity?, resolved: String?): TimeshiftStart {
        val manager = host.timeshift ?: return TimeshiftStart.NONE
        val key = timeshiftKey(channel)
        // The channel being left, parked by the manager with what was on screen — see [TimeshiftManager.open].
        val leaving = ts?.takeIf { it.channelKey != key }
        val leavingWallMs = leaving?.let { timeshiftWatchingWallMs() }
        val window = if (channel.catchup || channel.drmConfig != null) null else host.timeshiftWindowMinutes()
        if (window == null) {
            if (leaving != null) parkTimeshift()
            manager.watching(key)
            clearTimeshift()
            return TimeshiftStart.NONE
        }
        if (engines.exoUrl != null && !TimeshiftServer.isLocal(engines.exoUrl)) stopExoEngine()
        if (engines.mpvHasStream) engines.mpvStopAndAwaitRelease()
        val stalker = host.needsResolve(source)
        var minted = resolved
        val headers = StreamHeaders.decode(SourceOverrides.headersWithReferer(channel.httpHeaders, source))
        val target = TimeshiftDownloader.Target(
            url = {
                val first = minted
                when {
                    !stalker -> channel.streamUrl
                    // The tune's own link first; every reconnect mints a fresh one (a link is single-use).
                    first != null -> first.also { minted = null }
                    else -> host.resolve(source!!, channel.streamUrl)
                }
            },
            userAgent = StreamHeaders.userAgentOf(headers)
                ?: source?.userAgent?.takeIf { it.isNotBlank() }
                ?: StalkerClient.DEFAULT_MAG_USER_AGENT.takeIf { stalker }
                ?: HttpClient.FALLBACK_USER_AGENT.takeIf { LiveStreamQuirks.blocksDefaultUserAgent(channel.streamUrl) }
                ?: HttpClient.DEFAULT_USER_AGENT,
            headers = headers,
            maxVideoHeight = host.maxVideoHeight(),
            sourceId = channel.sourceId,
        )
        val opened = manager.open(key, target, window, TIMESHIFT_FIRST_PIECE_MS, leavingWallMs)
        if (opened == null) {
            engineLog("timeshift: '${channel.name}' cannot be saved — playing it directly")
            clearTimeshift()
            return TimeshiftStart.FAILED
        }
        ts = opened.session
        val resumeAt = opened.resumeAtWallMs
        val mode = if (resumeAt == null) SettingsRepository.ResumeMode.ASK else host.timeshiftResumeMode()
        // AUTO opens the copy where the user was; NEVER plays it from the live edge. Neither asks.
        tsFromIndex = if (mode == SettingsRepository.ResumeMode.AUTO && resumeAt != null) opened.session.pieceAt(resumeAt) else null
        tsWindowSec = window * 60
        // The copy is plain TS or fragmented MP4 on loopback: no container hint, no fallback address,
        // no licence, and the provider's headers stay with the downloader. A zoom or volume chosen on it
        // is the channel's, so it is kept under the channel's own address when the channel has no key.
        val direct = request(channel, source)
        tsRequest = direct.copy(
            meta = direct.meta.copy(contentKey = direct.meta.contentKey ?: channel.playStreamUrl(source)),
            httpHeaders = null, drmConfig = null, manifestType = null, directSource = null,
        )
        publishTimeshift(resumeAtWallMs = resumeAt.takeIf { mode == SettingsRepository.ResumeMode.ASK })
        engineLog("timeshift: '${channel.name}' plays from its saved copy")
        return TimeshiftStart.COPY
    }

    private enum class TimeshiftStart {
        /** No copy for this channel: timeshift off, a catch-up channel, a protected one. */
        NONE,
        /** It plays from its saved copy. */
        COPY,
        /** A copy was tried and received nothing in time; the channel plays directly. */
        FAILED,
    }

    /** The user left the channel: stop saving it, but keep it for a return. */
    private fun parkTimeshift() {
        val session = ts ?: return
        host.timeshift?.park(session, timeshiftWatchingWallMs())
        clearTimeshift()
    }

    private fun clearTimeshift() {
        ts = null
        tsRequest = null
        _localTimeshift.value = null
    }

    private fun publishTimeshift(resumeAtWallMs: Long?) {
        val session = ts ?: return
        _localTimeshift.value = LocalTimeshift(session = session, resumeAtWallMs = resumeAtWallMs)
    }

    /** The copy on screen is further behind its live edge than a player keeps buffered (a pause). */
    private fun behindLive(): Boolean {
        val watching = timeshiftWatchingWallMs() ?: return false
        val edge = ts?.playableEdgeWallMs() ?: return false
        return edge - watching > LIVE_SLACK_MS
    }

    private fun localUrl(): String? = ts?.takeIf { !it.isClosed }?.let { TimeshiftServer.urlFor(it, tsFromIndex) }

    /**
     * The copy could not reconnect (an outage longer than its reconnect budget): the channel is opened again
     * instead. Giving up here left the engine on the copy's closed loopback address, and its own "network
     * restored" retry asked that address for ever (404) — "Reconnecting…" that never ended. A fresh tune
     * starts a new copy when the provider answers, or plays the channel directly when it does not, and the
     * live engines' own outage handling takes it from there.
     */
    private fun onTimeshiftLost(why: String) {
        val lostKey = ts?.channelKey
        val channel = current
        clearTimeshift()
        // Opened again even while the app is hidden: [start] then only remembers it for the return.
        if (channel != null) {
            engineLog("'${channel.name}' — its saved copy lost the connection ($why); opening it again")
            tune(channel)
            return
        }
        // The pane was showing the copy (Back from full screen keeps it saving): preview it directly.
        val pane = lastPreview?.takeIf { timeshiftKey(it.first) == lostKey && TimeshiftServer.isLocal(engines.exoUrl) } ?: return
        engineLog("'${pane.first.name}' — the pane's saved copy lost the connection ($why); previewing it directly")
        preview(pane.first, pane.second)
    }

    private fun timeshiftKey(channel: ChannelEntity): String = "${channel.sourceId}:${channel.id}"

    // --- Engines ----------------------------------------------------------------------------------

    /**
     * Open [channel] on ExoPlayer and watch it. If ExoPlayer already holds this channel — the preview
     * the user just pressed OK on — it is promoted (unmuted) instead of rebuilt.
     */
    private suspend fun startOnExo(channel: ChannelEntity, source: SourceEntity?, token: Int, resolved: String? = null) {
        mpvOutcomeJob?.cancel() // ExoPlayer owns the channel now
        _liveOnExo.value = true
        if (engines.mpvHasStream && singleSessionPanel(channel, source)) {
            // mpv's stop is asynchronous: on a one-connection panel ExoPlayer opening while mpv still holds
            // the previous channel's socket is the app competing with itself for the only session (458).
            // Wait for mpv to let go first; bounded by mpv's release timeout, and only on such a panel.
            engines.mpvStopAndAwaitRelease()
            if (!isCurrent(token)) return // zapped on while mpv released
        } else {
            engines.mpvStop() // mpv lets go of the connection and the decoder before ExoPlayer claims either
        }
        val local = localUrl()
        if (local != null) {
            // The same address is not the same picture after a pause: "live" then means re-opening it.
            if (engines.exoUrl == local && exoHolds(channel) && !behindLive()) {
                engines.exoSetMuted(false)
            } else {
                engines.exoReleaseUhdDecoder()
                exoStalkerCmd = null
                setReconnect(null, null)
                exoPlay(channel, local, muted = false, tsRequest ?: request(channel, source))
            }
            host.onEngineStarted()
            watchExo(channel, source, token)
            return
        }
        if (host.needsResolve(source)) {
            startOnExoStalker(channel, source!!, token, resolved)
            return
        }
        val url = exoUrlFor(channel, source)
        if (engines.exoUrl == url && exoHolds(channel)) {
            engines.exoSetMuted(false) // promote — instant if already playing, otherwise keeps loading
        } else {
            // Leaving a UHD channel: release its 4K decoder before the rebuild (no-op for SD/HD).
            engines.exoReleaseUhdDecoder()
            exoStalkerCmd = null
            setReconnect(null, null)
            exoPlay(channel, url, muted = false, request(channel, source))
        }
        host.onEngineStarted()
        watchExo(channel, source, token)
    }

    private suspend fun startOnExoStalker(channel: ChannelEntity, source: SourceEntity, token: Int, resolved: String?) {
        if (exoStalkerCmd == channel.streamUrl && resolved == null && exoHolds(channel)) {
            engines.exoSetMuted(false) // promote the preview that already holds this command
            setReconnect(channel, source)
            host.onEngineStarted()
            watchExo(channel, source, token)
            return
        }
        exoResolveJob?.cancel()
        engines.exoReleaseUhdDecoder()
        if (resolved != null) {
            // Already minted by this tune: start now, so the caller's next line finds the stream there.
            playExoStalker(channel, source, token, resolved)
            return
        }
        // The channel being left plays on while the link is minted; silenced, it cannot be heard under
        // the new channel's name, for ever if the portal gives no link.
        if (engines.exoUrl != null) engines.exoSetMuted(true)
        // Detached: minting is a network call, and a ladder step that got here from a watcher must not
        // die with that watcher when [watchExo] replaces it.
        exoResolveJob = scope.launch {
            val url = host.resolve(source, channel.streamUrl)
            if (!isCurrent(token)) return@launch // zapped away while minting
            if (url == null) {
                // The channel being left goes first, so the ladder does not mistake its reconnects for
                // this channel's.
                stopExoEngine()
                advance(channel, source, HandOver("the portal gave no link for it"), token, aboutFormat = false)
                return@launch
            }
            playExoStalker(channel, source, token, url)
        }
    }

    private fun playExoStalker(channel: ChannelEntity, source: SourceEntity, token: Int, url: String) {
        exoStalkerCmd = channel.streamUrl
        setReconnect(channel, source)
        exoPlay(channel, url, muted = false, request(channel, source))
        host.onEngineStarted()
        watchExo(channel, source, token)
    }

    /** Put [channel] on ExoPlayer, releasing mpv first when it holds the stream — mpv's stop is
     *  asynchronous, and handing over too early makes the app its own competitor for a session. */
    private suspend fun switchToExo(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        host.onBackToLiveEdge()
        if (!_liveOnExo.value) {
            engines.mpvStopAndAwaitRelease()
            delay(OwnTVPlayer.SURFACE_HANDOFF_MS)
            if (!isCurrent(token)) return
        }
        startOnExo(channel, source, token)
    }

    /**
     * Open [channel] on mpv — a pinned channel, "mpv first", or ExoPlayer having given up.
     *
     * [forceTs] marks the `.ts` rung: "Prefer HLS" must not rewrite the URL. [resolved] is the first
     * rung's already-minted Stalker link; later rungs mint afresh, because a spent link is not reusable.
     */
    private suspend fun startOnMpv(
        channel: ChannelEntity,
        source: SourceEntity?,
        reason: String,
        token: Int,
        forceTs: Boolean = false,
        resolved: String? = null,
    ) {
        engineLog("starting mpv for '${channel.name}' — reason=$reason")
        host.onBackToLiveEdge()
        // What ExoPlayer discovered before it let go: some panels redirect their advertised `.ts` to HLS,
        // and handing mpv that misleading URL traps FFmpeg at the manifest EOF. "Discovered" strictly
        // means ExoPlayer asked for something that was NOT HLS and got HLS anyway — an `.m3u8` we
        // requested teaches nothing about the `.ts` endpoint, and recording it branded a whole panel.
        val exoTuned = engines.exoUrl
        val exoDiscoveredHls = _liveOnExo.value && engines.exoIsHls &&
            exoTuned != null && !LiveStreamQuirks.isExplicitHlsUrl(exoTuned)
        exoWatchJob?.cancel() // mpv owns the channel now
        exoResolveJob?.cancel()
        mpvOutcomeJob?.cancel()
        _liveOnExo.value = false
        exoStalkerCmd = null
        stopExoEngine()
        awaitExoRelease()
        if (!isCurrent(token)) {
            // The only exit that leaves the screen on mpv's surface with nothing loaded. Normal when the
            // user zapped during the release wait; in a support log it tells "abandoned" from "vanished".
            engineLog("mpv handoff for '${channel.name}' abandoned — the channel changed while ExoPlayer released")
            return
        }
        localUrl()?.let { local ->
            setReconnect(null, null)
            engines.mpvPlay(local, tsRequest ?: request(channel, source))
            host.onEngineStarted()
            watchMpv(channel, source, token)
            return
        }
        val stalker = host.needsResolve(source)
        val raw = when {
            !stalker -> channel.streamUrl
            resolved != null -> resolved
            else -> host.resolve(source!!, channel.streamUrl) ?: run {
                // Returning here left no ladder, and the channel being left playing on mpv under this one's
                // name. That channel stops, so neither it nor Retry brings it back: the next rung, or the error.
                if (!isCurrent(token)) return
                engines.mpvStop()
                advance(channel, source, HandOver("the portal gave no link for it"), token, aboutFormat = false)
                return
            }
        }
        // Same "Prefer HLS" opt-out as the ExoPlayer URL, but keyed to mpv's OWN verdict: ExoPlayer
        // failing this channel's `.m3u8` says nothing about whether mpv can play it.
        val preferred = if (forceTs || LiveStreamQuirks.lacksHlsVariantMpv(channel.streamUrl)) raw
            else resolveStreamUrl(raw, source)
        // Against the PANEL: the redirect is the provider's, so every later channel starts out knowing.
        if (exoDiscoveredHls) LiveStreamQuirks.rememberHlsRedirect(preferred)
        val url = if (LiveStreamQuirks.isKnownHls(preferred)) LiveStreamQuirks.toHlsUrl(preferred) else preferred
        if (!isCurrent(token)) return // zapped away while minting
        setReconnect(if (stalker) channel else null, source)
        engines.mpvPlay(url, request(channel, source))
        host.onEngineStarted()
        watchMpv(channel, source, token)
    }

    /**
     * Let ExoPlayer's decoder go before mpv initialises. Nothing exposes "the MediaCodec is released",
     * so the only alternative to waiting is guessing, and guessing short reproduces the 0x80001000
     * codec-claim failure. Measured at ≈500 ms on a Realtek box.
     *
     * Only the part of the wait that has not already passed since ExoPlayer was last stopped: a tune
     * that starts on mpv with nothing on ExoPlayer for a while has no decoder to wait for, and half a
     * second of black on each of those would be a handover cost charged to a tune that never handed over.
     */
    private suspend fun awaitExoRelease() {
        val stoppedAt = exoStoppedAtMs ?: return
        val left = OwnTVPlayer.SURFACE_HANDOFF_MS - (host.nowMs() - stoppedAt)
        if (left > 0) delay(left)
    }

    private fun stopExoEngine() {
        if (engines.exoUrl != null) exoStoppedAtMs = host.nowMs()
        exoChannelId = null
        engines.exoStop()
    }

    // --- Watchers ---------------------------------------------------------------------------------

    private fun watchExo(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        exoWatchJob?.cancel()
        exoWatchJob = scope.launch {
            engines.watchExo(
                channelName = channel.name,
                // A watchdog outlives the tune that armed it; firing after that would stop a stream
                // nobody complained about.
                stillOurs = { isStillExo(token) },
                // Into the ladder rather than straight to mpv: the ladder decides what "next" means.
                handOver = { reason -> advance(channel, source, reason, token) },
                onOpened = {
                    exoOpened = true
                    noteOpened(channel)
                    standDownAlarm()
                },
                // A provider back-off is a wait OwnTV agreed to; it is not charged to the budget.
                postponeDeadline = { ladder.postponeDeadline(it) },
                log = ::engineLog,
            )
        }
    }

    /**
     * mpv runs its own retry and format ladder first, so its deadline is looser than ExoPlayer's.
     *
     * After the channel opens, the watch goes on: once mpv's own reconnects are spent it puts its error on
     * screen and stays there, while ExoPlayer — allowed, and never tried — might still play it. That
     * channel is offered to ExoPlayer once per tune, with a fresh budget (the opening one is long spent by
     * then), as ExoPlayer's own after-opening watchdog hands its failures to mpv.
     */
    private fun watchMpv(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        mpvOutcomeJob?.cancel()
        mpvOutcomeJob = scope.launch {
            val outcome = engines.awaitMpvOutcome(MPV_OPEN_TIMEOUT_MS)
            if (!isStillMpv(token)) return@launch
            val reason = when {
                outcome == null -> HandOver("mpv never opened it (${MPV_OPEN_TIMEOUT_MS / 1000}s, no picture and no error)")
                outcome.opened -> {
                    engineLog("'${channel.name}' opened on mpv")
                    noteOpened(channel)
                    standDownAlarm()
                    val failure = engines.awaitMpvFailure()
                    if (!isStillMpv(token)) return@launch
                    val why = "mpv lost it after playing: $failure"
                    if (mpvHandedBack || !ladder.hasUntried(onMpv = false)) {
                        // Nothing to offer it to: mpv's own error stays up until the channel is opened again.
                        retuneLater(channel, token, why)
                        return@launch
                    }
                    mpvHandedBack = true
                    ladder.restartDeadline(host.nowMs(), armedBudgetMs)
                    // Not about the format: the stream played, so the other engine goes first.
                    advance(channel, source, HandOver(why), token, aboutFormat = false)
                    return@launch
                }
                else -> HandOver.engineError("mpv couldn't play it", outcome.error)
            }
            advance(channel, source, reason, token)
        }
    }

    // --- The ladder -------------------------------------------------------------------------------

    private suspend fun arm(
        channel: ChannelEntity,
        source: SourceEntity?,
        preference: EnginePreference,
        token: Int,
        /** When this tune began, so time already spent on it is charged to the budget. */
        startedAtMs: Long = host.nowMs(),
    ) {
        forceTsFor = null
        mpvHandedBack = false
        exoOpened = false
        exoHandedOn = false
        armedBudgetMs = budgetMsFor(source)
        ladder.arm(channel.streamUrl, preference, budgetMs = armedBudgetMs, nowMs = startedAtMs) {
            // A saved copy is one address; the ladder is only the two engines.
            ts == null && hasHlsAlternative(channel, source)
        }
        startAlarm(channel, token)
    }

    /** "Give up after" for [source]'s channels: the playlist's own, else the setting; [LiveLadder.NO_BUDGET] for Never. */
    private suspend fun budgetMsFor(source: SourceEntity?): Long {
        val secs = SourceOverrides.liveTuneTimeoutSecsOf(source) ?: host.globalBudgetSecs()
        return if (secs <= 0) LiveLadder.NO_BUDGET else secs * 1000L
    }

    /**
     * The alarm behind "Give up after", so the budget bounds the black screen rather than only the
     * decision to climb another rung: a rung entered at 24 s with a 35 s timeout of its own would
     * otherwise run to 59 s. The deadline is re-read on each pass, so a postponement moves the alarm.
     * A channel that opens stands the alarm down — later stalls belong to the watchdogs.
     */
    private fun startAlarm(channel: ChannelEntity, token: Int) {
        deadlineJob?.cancel()
        deadlineJob = scope.launch {
            while (ladder.owns(channel.streamUrl)) {
                val left = (ladder.deadlineAt() ?: return@launch) - host.nowMs()
                if (left <= 0) break
                delay(left)
            }
            // Both gates matter: the ladder can still own a channel the user walked away from, and this
            // alarm stops an engine — on mpv's side the shared player, which may be showing a film.
            if (!ladder.owns(channel.streamUrl)) return@launch
            if (!isCurrent(token)) return@launch
            val detail = "no picture within ${armedBudgetMs / 1000}s of tuning"
            engineLog("'${channel.name}' — giving up: $detail")
            host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_NO_FALLBACK, "'${channel.name}': $detail")
            exoWatchJob?.cancel()
            exoResolveJob?.cancel()
            mpvOutcomeJob?.cancel()
            mpvHandoffJob?.cancel()
            exoHandoffJob?.cancel()
            abandon(channel, detail, token)
        }
    }

    private fun standDownAlarm() {
        deadlineJob?.cancel()
        deadlineJob = null
    }

    /**
     * Move to the next untried rung after a failure, or give up when there is nothing left. The only
     * place the ladder is climbed, from either engine's watcher — which is what makes "each rung at most
     * once" hold, and that finiteness is what stops a channel bouncing between the engines for ever.
     */
    private suspend fun advance(
        channel: ChannelEntity,
        source: SourceEntity?,
        handOver: HandOver,
        token: Int,
        /** Whether the failure says anything about the stream's format; by default, unless it was a refusal. */
        aboutFormat: Boolean = !handOver.refused,
    ) {
        val reason = handOver.text
        if (!isCurrent(token) || !ladder.owns(channel.streamUrl)) return // a newer tune owns the ladder now
        val nowMs = host.nowMs()
        // ExoPlayer played this channel, then found its content unplayable (not a connection problem).
        // The opening budget is long spent by then, which would refuse mpv, the engine most likely to
        // play it: give this handover a fresh one.
        if (_liveOnExo.value && engines.exoContentBroken) ladder.restartDeadline(nowMs, armedBudgetMs)
        // ExoPlayer played it and then lost it for good (a freeze it could not recover from): mpv gets it
        // once per tune with a fresh budget, as ExoPlayer does when mpv loses a channel ([watchMpv]).
        else if (_liveOnExo.value && exoOpened && !exoHandedOn && ladder.hasUntried(onMpv = true)) {
            exoHandedOn = true
            ladder.restartDeadline(nowMs, armedBudgetMs)
        }
        val outOfTime = ladder.expired(nowMs)
        // A panel refusing the *request* (a busy 458, a 403, a rate limit) says nothing about the format,
        // so nothing may be learned from it.
        val next = ladder.advance(failureWasAboutFormat = aboutFormat, nowMs = nowMs) ?: run {
            val detail = if (outOfTime) "$reason — gave up after ${armedBudgetMs / 1000}s" else reason
            // Nowhere to go, but ExoPlayer is still reconnecting a channel that played. Abandoning here
            // sets its gaveUp flag, which stops those reconnects: measured on an upstream outage of ~50s
            // with the link still up (so no "network restored" to resume on), the next connect failure
            // left a black screen until the user pressed Retry. Once its own ladder is spent, its
            // watchdog hands that failure back here, and the channel is opened again later ([retuneLater]).
            if (_liveOnExo.value && engines.exoStillReconnecting) {
                engineLog("'${channel.name}' — no fallback left ($detail); leaving ExoPlayer's own reconnects running")
                return
            }
            engineLog("'${channel.name}' — no fallback left ($detail)")
            host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_NO_FALLBACK, "'${channel.name}': $detail")
            abandon(channel, detail, token)
            return
        }
        val label = ladder.label(next)
        engineLog("'${channel.name}' falling back to $label ($reason)")
        // A channel that had opened stood the alarm down; the rung it now climbs to is bounded by "Give up
        // after" again (on what is left of the budget, or the fresh one given above), not only by that
        // engine's own open timeout.
        if (deadlineJob?.isActive != true) startAlarm(channel, token)
        // Before the switch, so the record still names the engine that failed.
        host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_FALLBACK, "'${channel.name}': $label — $reason")
        if (next.onMpv) {
            // Detached on purpose. Every automatic rung is dispatched from inside a watcher job, and the
            // handoff cancels those watchers the moment it takes over — run inline it would cancel itself
            // at its first suspension point: mpv's surface up, mpv never asked to load, a black screen.
            mpvHandoffJob?.cancel()
            mpvHandoffJob = scope.launch { startOnMpv(channel, source, reason, token, forceTs = !next.isHls) }
        } else {
            forceTsFor = if (next.isHls) null else channel.streamUrl
            // Detached for the same reason: ExoPlayer taking over cancels mpv's watcher, and on a
            // one-connection panel it then waits for mpv's release — inside that watcher it would be
            // cancelled there, with ExoPlayer never asked to play.
            exoHandoffJob?.cancel()
            exoHandoffJob = scope.launch { switchToExo(channel, source, token) }
        }
    }

    /** Put the failure on screen: a stream that delivers no segment produces no frame AND no error, so
     *  the honest answer is written by whoever decided to stop trying — on the engine the HUD reads. */
    private fun abandon(channel: ChannelEntity, detail: String, token: Int) {
        val reason = "'${channel.name}': $detail"
        if (_liveOnExo.value) engines.exoAbandon(reason) else engines.mpvAbandon(reason)
        retuneLater(channel, token, detail)
    }

    /** [channel] shows a picture: a later give-up on it opens it again ([retuneLater]). */
    private fun noteOpened(channel: ChannelEntity) {
        playedChannelId = channel.id
        openedAtMs = host.nowMs()
    }

    /**
     * Open [channel] again after a pause, when this tune gave up on it and it has shown a picture since the
     * user picked it. "Give up after" bounds the wait for a first picture and each engine's reconnects are
     * finite, so a channel that dropped later (an upstream outage, a feed slowed to a trickle) used to stay
     * on its error until the user changed channel, for hours on a set left playing. A channel that never
     * played keeps its failure, as before.
     *
     * The pause doubles from [RETUNE_FIRST_PAUSE_MS] up to [RETUNE_MAX_PAUSE_MS] while re-tunes bring no
     * lasting picture back, and starts over once one has held for [RETUNE_HEALTHY_MS]. Whatever replaces
     * this tune (another channel, the engine button, leaving full screen, the app hidden) cancels it.
     */
    private fun retuneLater(channel: ChannelEntity, token: Int, why: String) {
        if (playedChannelId != channel.id || !isCurrent(token)) return
        val nowMs = host.nowMs()
        if (openedAtMs?.let { nowMs - it >= RETUNE_HEALTHY_MS } == true) retunePauseMs = RETUNE_FIRST_PAUSE_MS
        openedAtMs = null
        val pauseMs = retunePauseMs
        retunePauseMs = (pauseMs * 2).coerceAtMost(RETUNE_MAX_PAUSE_MS)
        engineLog("'${channel.name}' — opening it again in ${pauseMs / 1000}s ($why)")
        val tuneAtGiveUp = tuneJob
        retuneJob?.cancel()
        retuneJob = scope.launch {
            delay(pauseMs)
            if (!isCurrent(token)) return@launch
            // A newer [launch] (a pick still checking its channel, a catch-up) has not reached its token yet:
            // [tune] would cancel it, and the user's choice would lose to this channel.
            if (tuneJob !== tuneAtGiveUp && tuneJob?.isActive == true) return@launch
            // A failed ExoPlayer still holds the address, and [startOnExo] would only unmute its error.
            if (engines.exoFailed) stopExo()
            tune(channel)
        }
    }

    private fun cancelLadderJobs() {
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        mpvOutcomeJob?.cancel()
        mpvHandoffJob?.cancel()
        exoHandoffJob?.cancel()
        deadlineJob?.cancel()
        retuneJob?.cancel()
    }

    // --- Small helpers ----------------------------------------------------------------------------

    /** The tune [token] was taken for is still the one in charge (see [tuneToken]). */
    private fun isCurrent(token: Int): Boolean = token == tuneToken

    private fun isStillExo(token: Int): Boolean = _liveOnExo.value && isCurrent(token)

    private fun isStillMpv(token: Int): Boolean = !_liveOnExo.value && isCurrent(token)

    /** The panel allows one stream at a time: it said so at sync (`max_connections = 1`) or was caught
     *  refusing a second session this run. */
    private fun singleSessionPanel(channel: ChannelEntity, source: SourceEntity?): Boolean =
        source?.maxConnections == 1 || LiveStreamQuirks.isSingleSession(channel.streamUrl)

    private fun blockedBySingleSession(url: String, channel: ChannelEntity): Boolean {
        val blocked = (engines.mpvHasStream && LiveStreamQuirks.isSingleSession(url)) ||
            host.downloadHoldsOnlyStream(channel.sourceId)
        _previewBlocked.value = blocked
        return blocked
    }

    /** [blockedBySingleSession] for a Stalker channel before its link exists: what the playlist says about
     *  its session limit, and the download guard. */
    private fun blockedBeforeMint(channel: ChannelEntity, source: SourceEntity?): Boolean {
        val blocked = (engines.mpvHasStream && singleSessionPanel(channel, source)) ||
            host.downloadHoldsOnlyStream(channel.sourceId)
        _previewBlocked.value = blocked
        return blocked
    }

    /**
     * Which of the channel's two addresses ExoPlayer should ask for: the "Prefer HLS" `.m3u8`, except on
     * the ladder's `.ts` rung or a channel already caught this session having no working `.m3u8`.
     */
    private fun exoUrlFor(channel: ChannelEntity, source: SourceEntity?): String =
        if (forceTsFor == channel.streamUrl || LiveStreamQuirks.lacksHlsVariant(channel.streamUrl)) channel.streamUrl
        else channel.playStreamUrl(source)

    /** Whether "Prefer HLS" rewrites this channel's URL at all; if not, HLS and TS rungs are one
     *  attempt and the ladder drops the HLS ones. A Stalker command is not a URL. */
    private fun hasHlsAlternative(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && channel.playStreamUrl(source) != channel.streamUrl

    /** Whether this channel's panel was caught refusing its own signed segment URLs. Stalker is excluded:
     *  its command has no host to key on until minted — a network call routing must not make. */
    private fun panelRefusesSegments(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && LiveStreamQuirks.refusesSegments(channel.playStreamUrl(source))

    private fun panelCertificateUntrusted(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && LiveStreamQuirks.distrustsCertificate(channel.playStreamUrl(source))

    /**
     * Install the Stalker reconnect link on both engines while a Stalker channel plays, so a mid-session
     * stream death mints a fresh `create_link` instead of looping on the expired one; cleared otherwise.
     */
    private fun setReconnect(channel: ChannelEntity?, source: SourceEntity?) {
        if (channel == null || source == null || !host.needsResolve(source)) {
            engines.setReconnectProvider(null)
            return
        }
        engines.setReconnectProvider(
            ReconnectUrlProvider {
                try {
                    host.resolve(source, channel.streamUrl)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(ENGINE_TAG, "stalker reconnect re-resolve failed '${channel.name}'", e)
                    null
                }
            },
        )
    }

    private fun request(channel: ChannelEntity, source: SourceEntity?) = LiveRequest(
        meta = host.meta(channel),
        userAgent = source?.userAgent,
        prerollSecs = source?.livePrerollSecs?.takeIf { it >= 0 },
        liveBuffer = source?.liveLatencyMode?.let { mode ->
            LiveBuffer.Override(LiveBuffer.effectiveSeconds(LiveLatency.fromName(mode), source.liveLatencyCustomSecs))
        },
        httpHeaders = SourceOverrides.headersWithReferer(channel.httpHeaders, source),
        drmConfig = channel.drmConfig,
        manifestType = channel.manifestType,
        directSource = channel.directSource,
    )

    /** Routing decisions go to logcat unconditionally (`adb logcat -s LiveEngine`) and to the
     *  diagnostics ring. Channel names only — never a stream URL. */
    private fun engineLog(message: String) {
        android.util.Log.i(ENGINE_TAG, message)
        LiveDiagnosticsLog.event("engine: $message")
    }

    /**
     * The [Host] both apps use: pins from [ForceMpvStore], the settings store, the playlist row, and
     * Stalker minting through [StreamUrlResolver]. [label] is the line under the channel name (the
     * television's "#123"); [sourceOf] lets the television read its warm playlist map.
     */
    class CoreHost(
        private val context: Context,
        private val settings: SettingsRepository,
        private val sourceDao: SourceDao,
        private val resolver: StreamUrlResolver,
        private val forceMpvStore: ForceMpvStore,
        private val label: (ChannelEntity) -> String? = { null },
        private val sourceLookup: (suspend (Long) -> SourceEntity?)? = null,
        private val engineStarted: () -> Unit = {},
        private val backToLiveEdge: () -> Unit = {},
        /** Core's `DownloadWatchGuard.holdsOnlyStream`; see [Host.downloadHoldsOnlyStream]. */
        private val downloadHolds: (Long) -> Boolean = { false },
    ) : Host {
        override suspend fun sourceOf(sourceId: Long): SourceEntity? =
            sourceLookup?.invoke(sourceId) ?: sourceDao.getById(sourceId)

        override fun needsResolve(source: SourceEntity?): Boolean = resolver.needsResolve(source)

        override fun downloadHoldsOnlyStream(sourceId: Long): Boolean = downloadHolds(sourceId)

        // A cancelled tune must stay cancelled: read as "no link", it would carry on as a failed mint.
        override suspend fun resolve(source: SourceEntity, cmd: String): String? =
            try {
                resolver.resolve(source, cmd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker resolve failed", e)
                null
            }

        override suspend fun enginePin(channel: ChannelEntity): Boolean? =
            forceMpvStore.pinFor(pinKey(channel), channel.streamUrl)

        override suspend fun pin(channel: ChannelEntity, onMpv: Boolean) {
            // The stable key, with any legacy URL-keyed entry cleared so an older pin cannot contradict it.
            val key = pinKey(channel)
            forceMpvStore.pin(key ?: channel.streamUrl, onMpv)
            if (key != null) forceMpvStore.forget(channel.streamUrl)
        }

        // Both wait for the settings snapshot, so a tune started at a cold start — Last-channel
        // autoplay — is routed and budgeted by the stored settings, never by defaults.
        override suspend fun globalPreference(): EnginePreference =
            PlaybackSettings.await(settings).liveEnginePreference

        override suspend fun globalBudgetSecs(): Int = PlaybackSettings.await(settings).liveTuneTimeoutSecs

        override fun meta(channel: ChannelEntity): MediaMeta = MediaMeta(
            title = channel.name,
            subtitle = label(channel),
            logoUrl = channel.displayLogoUrl,
            contentKey = pinKey(channel),
        )

        override fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String) =
            PlaybackErrorLog.event(
                context = context,
                engine = if (onExo) "ExoPlayer" else "mpv",
                live = true,
                reason = reason,
                detail = detail,
            )

        override fun onEngineStarted() = engineStarted()
        override fun onBackToLiveEdge() = backToLiveEdge()

        override val timeshift: TimeshiftManager? by lazy {
            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<TimeshiftManager>()
        }

        override suspend fun timeshiftWindowMinutes(): Int? =
            if (settings.timeshiftEnabled.first()) settings.timeshiftWindowMinutes.first() else null

        override suspend fun timeshiftResumeMode(): SettingsRepository.ResumeMode = settings.timeshiftResumeMode.first()

        override suspend fun maxVideoHeight(): Int? =
            PlaybackSettings.await(settings).maxVideoHeight.takeIf { it > 0 }

        private fun pinKey(channel: ChannelEntity): String? =
            enginePinKey(channel.sourceId, tv.own.owntv.core.model.MediaType.LIVE.name, channel.remoteId)
    }

    companion object {
        /** Tag for the engine decisions, so a support log can be filtered to just them. */
        const val ENGINE_TAG = "LiveEngine"

        /**
         * How long mpv gets to produce a picture before the ladder moves on. Looser than ExoPlayer's:
         * mpv walks its own internal retry and format ladder first.
         *
         * With the default "Give up after" (30 s) the tune's alarm ends a silent mpv open before this
         * does. This bound is the one that acts when the budget is off or set above 35 s.
         */
        const val MPV_OPEN_TIMEOUT_MS = 35_000L

        /**
         * The first pause before a channel that gave up after playing is opened again ([retuneLater]):
         * time for the provider to let the dropped session go, short enough that a brief outage costs
         * seconds rather than a trip back to the channel list.
         */
        const val RETUNE_FIRST_PAUSE_MS = 10_000L

        /** The longest pause between re-tunes: a provider that is down is asked about once a minute. */
        const val RETUNE_MAX_PAUSE_MS = 60_000L

        /** A picture that holds this long is a recovery, and the next give-up starts the pauses over. */
        const val RETUNE_HEALTHY_MS = 60_000L

        /** How long a new saved copy gets to receive its first bytes before the channel plays directly. */
        const val TIMESHIFT_FIRST_PIECE_MS = 12_000L

        /** What playing a channel directly is left at least, after its saved copy failed to start: the
         *  smallest "Give up after" on offer. */
        private val MIN_DIRECT_BUDGET_MS = LiveLadder.BUDGET_CHOICES_SECS.filter { it > 0 }.min() * 1000L

        /**
         * When "Give up after" counts from for a tune whose saved copy was tried from [startedAtMs] and
         * gave up at [nowMs]. That wait counts, but it can be most of the budget (12 s of 15), leaving
         * playing the channel directly almost nothing: it keeps at least [MIN_DIRECT_BUDGET_MS] (or the
         * whole budget, when a playlist sets a shorter one).
         */
        internal fun budgetStartAfterFailedCopy(startedAtMs: Long, nowMs: Long, budgetMs: Long): Long =
            if (budgetMs == LiveLadder.NO_BUDGET) startedAtMs
            else maxOf(startedAtMs, nowMs - budgetMs + minOf(MIN_DIRECT_BUDGET_MS, budgetMs))

        /** Behind the copy's edge by more than this is not live any more (the rewind counter's own slack). */
        const val LIVE_SLACK_MS = 8_000L
    }
}
