package tv.own.owntv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.EnginePreference
import tv.own.owntv.core.stalker.ReconnectUrlProvider

/**
 * The sequencing both apps used to hand-copy: superseding tunes, the ladder across engines, and the
 * "Give up after" alarm. Driven on virtual time against a fake engine pair.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveTuneControllerTest {

    private class FakeEngines : LiveEngines {
        val log = mutableListOf<String>()
        /** Stream opens and mpv releases in the order they happened, for the session-ordering tests. */
        val order = mutableListOf<String>()
        override var exoUrl: String? = null
        override var exoIsHls = false
        override var exoFailed = false
        override var exoStillReconnecting = false
        override var exoContentBroken = false
        override var mpvHasStream = false

        /** Complete with a reason to fail the ExoPlayer watch, or with null for "opened". */
        var exoWatch: CompletableDeferred<String?>? = null
        var mpvWatch: CompletableDeferred<MpvOutcome>? = null
        /** Set before the watch opens to fail the channel later, after it has played. */
        var exoLaterFailure: CompletableDeferred<String>? = null
        /** mpv's release wait runs out with the stream still held (a core stuck in a network read). */
        var mpvReleaseTimesOut = false

        override fun exoPlay(url: String, muted: Boolean, request: LiveRequest) {
            exoUrl = url
            exoFailed = false // a new load clears the engine's error, as the real one does
            log += "exo:$url"
            order += "exo-open"
        }
        override fun exoSetMuted(muted: Boolean) { log += if (muted) "exo-mute" else "exo-unmute" }
        override fun exoStop() { exoUrl = null; exoFailed = false }
        override fun exoReleaseUhdDecoder() {}
        // As the engine does: the failure is its state until it is stopped or plays something else.
        override fun exoAbandon(reason: String) { exoFailed = true; log += "exo-abandon" }

        override suspend fun watchExo(
            channelName: String,
            stillOurs: () -> Boolean,
            handOver: suspend (HandOver) -> Unit,
            onOpened: () -> Unit,
            postponeDeadline: (Long) -> Unit,
            log: (String) -> Unit,
        ) {
            val d = CompletableDeferred<String?>().also { exoWatch = it }
            val reason = d.await()
            if (reason == null) onOpened() else if (stillOurs()) handOver(HandOver(reason))
            if (reason == null) exoLaterFailure?.let { val r = it.await(); if (stillOurs()) handOver(HandOver(r)) }
        }

        override fun mpvPlay(url: String, request: LiveRequest) {
            mpvHasStream = true
            log += "mpv:$url"
        }
        override fun mpvStop() {
            if (mpvHasStream) order += "mpv-stop"
            mpvHasStream = false
        }
        override suspend fun mpvStopAndAwaitRelease() {
            if (mpvReleaseTimesOut) { delay(1_500); return }
            if (mpvHasStream) order += "mpv-released"
            mpvHasStream = false
        }
        override fun mpvAbandon(reason: String) { log += "mpv-abandon" }
        override suspend fun awaitMpvOutcome(timeoutMs: Long): MpvOutcome? {
            val d = CompletableDeferred<MpvOutcome>().also { mpvWatch = it }
            return withTimeoutOrNull(timeoutMs) { d.await() }
        }
        /** Complete to make mpv fail for good after it opened. */
        var mpvLaterFailure: CompletableDeferred<String>? = null
        override suspend fun awaitMpvFailure(): String =
            CompletableDeferred<String>().also { mpvLaterFailure = it }.await()
        override fun setReconnectProvider(provider: ReconnectUrlProvider?) {}
        var handOffCheck: (() -> Boolean)? = null
        override fun setSlideshowHandOff(check: () -> Boolean) { handOffCheck = check }
    }

    private class FakeHost(private val scope: TestScope) : LiveTuneController.Host {
        var preference = EnginePreference.EXO_FIRST
        var budgetSecs = 30
        var sourceDelayMs = 0L
        val pins = mutableListOf<Boolean>()
        val events = mutableListOf<PlayerFailureReason>()
        /** A Stalker playlist: every play mints a link, answered in turn from [links]. */
        var stalker = false
        val links = ArrayDeque<String?>()
        var resolveCalls = 0
        var downloadHolds = false

        override suspend fun sourceOf(sourceId: Long): SourceEntity? {
            if (sourceDelayMs > 0) delay(sourceDelayMs)
            return if (stalker) SourceEntity(id = sourceId, name = "portal", type = SourceType.STALKER, url = "http://portal.invalid/") else null
        }
        override fun needsResolve(source: SourceEntity?) = stalker && source != null
        override suspend fun resolve(source: SourceEntity, cmd: String): String? {
            resolveCalls++
            return links.removeFirstOrNull()
        }
        override fun downloadHoldsOnlyStream(sourceId: Long) = downloadHolds
        override suspend fun enginePin(channel: ChannelEntity): Boolean? = null
        override suspend fun pin(channel: ChannelEntity, onMpv: Boolean) { pins += onMpv }
        override suspend fun globalPreference() = preference
        override suspend fun globalBudgetSecs() = budgetSecs
        override fun meta(channel: ChannelEntity) = MediaMeta(title = channel.name)
        override fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String) {
            events += reason
        }
        override fun nowMs(): Long = scope.testScheduler.currentTime
    }

    private fun channel(id: Long) = ChannelEntity(
        id = id,
        sourceId = 1,
        name = "ch$id",
        streamUrl = "http://tune-controller-test.invalid/live/$id.ts",
    )

    private fun TestScope.controller(engines: FakeEngines, host: FakeHost) =
        LiveTuneController(backgroundScope, engines, host)

    @Test
    fun `remote takeover stops both engines and waits for the remaining Exo release time`() = runTest {
        val engines = FakeEngines().apply { exoUrl = "live"; mpvHasStream = true }
        val controller = controller(engines, FakeHost(this))
        controller.stopForHandoff()
        assertEquals(null, engines.exoUrl)
        assertEquals(listOf("mpv-released"), engines.order)
        assertEquals(OwnTVPlayer.SURFACE_HANDOFF_MS, testScheduler.currentTime)
    }

    @Test
    fun `remote takeover does not wait forever for a stuck mpv stop`() = runTest {
        val engines = FakeEngines().apply { mpvReleaseTimesOut = true; mpvHasStream = true }
        controller(engines, FakeHost(this)).stopForHandoff()
        assertEquals(1_500L, testScheduler.currentTime)
    }

    @Test
    fun `a newer tune supersedes one still waiting out the decoder release`() = runTest {
        val engines = FakeEngines().apply { exoUrl = "http://preview.invalid/x" }
        val host = FakeHost(this).apply { preference = EnginePreference.MPV_FIRST }
        val c = controller(engines, host)
        c.tune(channel(1))
        runCurrent() // channel 1 is now waiting for ExoPlayer's decoder before mpv
        host.preference = EnginePreference.EXO_FIRST
        c.tune(channel(2))
        advanceTimeBy(5_000)
        assertFalse("the superseded tune must never reach mpv", engines.log.any { it.startsWith("mpv:") })
        assertEquals(listOf("exo:${channel(2).streamUrl}"), engines.log)
    }

    @Test
    fun `an ExoPlayer failure climbs to mpv, and mpv failing too ends the tune`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this)
        val c = controller(engines, host)
        c.tune(channel(3))
        runCurrent()
        assertTrue(c.liveOnExo.value)
        engines.exoWatch!!.complete("boom")
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertFalse(c.liveOnExo.value)
        assertTrue(engines.log.contains("mpv:${channel(3).streamUrl}"))
        engines.mpvWatch!!.complete(MpvOutcome(opened = false, error = "nope"))
        runCurrent()
        assertEquals("mpv-abandon", engines.log.last())
        assertEquals(
            listOf(PlayerFailureReason.LIVE_FALLBACK, PlayerFailureReason.LIVE_NO_FALLBACK),
            host.events,
        )
    }

    @Test
    fun `the give-up alarm ends a tune that never opens`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(4))
        advanceTimeBy(9_000)
        assertFalse(engines.log.contains("exo-abandon"))
        advanceTimeBy(1_001)
        assertEquals("exo-abandon", engines.log.last())
        assertEquals(listOf(PlayerFailureReason.LIVE_NO_FALLBACK), host.events)
        advanceTimeBy(5 * 60_000)
        assertEquals("a channel that never played keeps its failure", 1, engines.log.count { it.startsWith("exo:") })
    }

    @Test
    fun `a channel that opens stands the alarm down`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(5))
        runCurrent()
        engines.exoWatch!!.complete(null)
        advanceTimeBy(60_000)
        assertFalse(engines.log.contains("exo-abandon"))
        assertTrue(host.events.isEmpty())
    }

    /** A channel plays, its ladder budget runs out, then it stalls for good. */
    private fun TestScope.stallAfterPlaying(
        engines: FakeEngines,
        preference: EnginePreference = EnginePreference.EXO_FIRST,
    ): FakeHost {
        val host = FakeHost(this).apply { budgetSecs = 10; this.preference = preference }
        stallAfterPlaying(engines, host)
        return host
    }

    /** [stallAfterPlaying] on [host], for the tests that go on to use the controller. */
    private fun TestScope.stallAfterPlaying(engines: FakeEngines, host: FakeHost): LiveTuneController {
        val c = controller(engines, host)
        c.tune(channel(6))
        runCurrent()
        val later = CompletableDeferred<String>().also { engines.exoLaterFailure = it }
        engines.exoWatch!!.complete(null)
        advanceTimeBy(60_000)
        later.complete("played, then stalled for 18s without recovering")
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        return c
    }

    /** As [stallAfterPlaying], with ExoPlayer the only engine: nothing is left to try. */
    private fun TestScope.stallAfterPlayingWithNoFallback(
        engines: FakeEngines,
        host: FakeHost = FakeHost(this).apply { budgetSecs = 10; preference = EnginePreference.EXO_ONLY },
    ): LiveTuneController = stallAfterPlaying(engines, host)

    @Test
    fun `a slideshow on ExoPlayer may go to mpv while mpv is untried`() = runTest {
        val engines = FakeEngines()
        controller(engines, FakeHost(this)).tune(channel(61))
        runCurrent()
        engines.exoWatch!!.complete(null)
        runCurrent()
        assertTrue(engines.handOffCheck!!())
    }

    @Test
    fun `a slideshow on ExoPlayer only keeps its picture`() = runTest {
        val engines = FakeEngines()
        controller(engines, FakeHost(this).apply { preference = EnginePreference.EXO_ONLY }).tune(channel(62))
        runCurrent()
        engines.exoWatch!!.complete(null)
        runCurrent()
        assertFalse(engines.handOffCheck!!())
    }

    @Test
    fun `a slideshow keeps its picture once mpv has had the channel`() = runTest {
        val engines = FakeEngines().apply { exoStillReconnecting = true }
        stallAfterPlaying(engines)
        assertTrue(engines.log.contains("mpv:${channel(6).streamUrl}"))
        assertFalse(engines.handOffCheck!!())
    }

    @Test
    fun `with nothing left to try, ExoPlayer's own reconnects are left running`() = runTest {
        val engines = FakeEngines().apply { exoStillReconnecting = true }
        stallAfterPlaying(engines, EnginePreference.EXO_ONLY)
        assertFalse(engines.log.contains("exo-abandon"))
    }

    @Test
    fun `with nothing left to try and ExoPlayer out of reconnects, the tune is abandoned`() = runTest {
        val engines = FakeEngines()
        stallAfterPlaying(engines, EnginePreference.EXO_ONLY)
        assertEquals("exo-abandon", engines.log.last())
    }

    @Test
    fun `a channel given up on after it played is opened again after a pause`() = runTest {
        val engines = FakeEngines()
        val c = stallAfterPlayingWithNoFallback(engines)
        assertEquals("exo-abandon", engines.log.last())
        engines.exoLaterFailure = null
        val opens = { engines.log.count { it == "exo:${channel(6).streamUrl}" } }
        advanceTimeBy(8_000)
        assertEquals(1, opens())
        advanceTimeBy(2_000) // past the first pause
        assertEquals("opened afresh, not its failed player unmuted", 2, opens())
        assertTrue(c.liveOnExo.value)
    }

    @Test
    fun `each re-tune that shows no picture waits longer, and a picture that holds starts the pauses over`() = runTest {
        val engines = FakeEngines()
        stallAfterPlayingWithNoFallback(engines) // given up at T, with a 10 s budget per tune
        engines.exoLaterFailure = null
        val opens = { engines.log.count { it == "exo:${channel(6).streamUrl}" } }
        advanceTimeBy(10_000) // T + 10.5 s: opened again, and it shows nothing
        assertEquals(2, opens())
        advanceTimeBy(29_000) // its budget ends at T + 20 s; the next pause is 20 s
        assertEquals(2, opens())
        advanceTimeBy(1_000)
        assertEquals(3, opens())
        // This one plays for two minutes before it is given up on: the pause is back to the first one.
        val later = CompletableDeferred<String>().also { engines.exoLaterFailure = it }
        engines.exoWatch!!.complete(null)
        advanceTimeBy(2 * 60_000)
        later.complete("played, then stalled for 18s without recovering")
        runCurrent()
        engines.exoLaterFailure = null
        advanceTimeBy(9_000)
        assertEquals(3, opens())
        advanceTimeBy(1_001)
        assertEquals(4, opens())
    }

    @Test
    fun `another channel picked during the pause is not left for the one given up on`() = runTest {
        val engines = FakeEngines()
        val c = stallAfterPlayingWithNoFallback(engines)
        engines.exoLaterFailure = null
        c.tune(channel(7)) // never opens: given up on at its budget, and never played, so not re-tuned
        advanceTimeBy(5 * 60_000)
        assertEquals(1, engines.log.count { it == "exo:${channel(6).streamUrl}" })
        assertEquals(1, engines.log.count { it == "exo:${channel(7).streamUrl}" })
    }

    @Test
    fun `a pick still on its way to the engine when the pause ends is not cancelled by the re-tune`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10; preference = EnginePreference.EXO_ONLY }
        val c = stallAfterPlayingWithNoFallback(engines, host) // given up at T; the re-tune is due at T + 10 s
        engines.exoLaterFailure = null
        advanceTimeBy(9_000) // T + 9.5 s
        host.sourceDelayMs = 1_000 // the pick is still reading its playlist when the pause ends
        c.tune(channel(7))
        advanceTimeBy(2_000)
        assertEquals("the channel given up on is not opened over the pick", 1, engines.log.count { it == "exo:${channel(6).streamUrl}" })
        assertEquals(1, engines.log.count { it == "exo:${channel(7).streamUrl}" })
        advanceTimeBy(5 * 60_000)
        assertEquals(1, engines.log.count { it == "exo:${channel(6).streamUrl}" })
    }

    @Test
    fun `a channel opened again after leaving it, and showing nothing this time, keeps its failure`() = runTest {
        val engines = FakeEngines()
        val c = stallAfterPlayingWithNoFallback(engines)
        engines.exoLaterFailure = null
        c.detach() // back to the channel list; the pane does not keep it
        c.stopExo()
        c.tune(channel(6)) // picked again: no picture within its budget
        advanceTimeBy(5 * 60_000)
        assertEquals("exo-abandon", engines.log.last())
        assertEquals(2, engines.log.count { it == "exo:${channel(6).streamUrl}" })
    }

    @Test
    fun `a stream ExoPlayer cannot play after it opened goes to mpv, budget or not`() = runTest {
        val engines = FakeEngines().apply { exoContentBroken = true }
        stallAfterPlaying(engines)
        assertTrue(engines.log.any { it.startsWith("mpv:") })
        assertFalse(engines.log.contains("exo-abandon"))
    }

    @Test
    fun `a channel ExoPlayer played and then lost gets mpv once, long after the budget`() = runTest {
        val engines = FakeEngines().apply { exoStillReconnecting = true }
        val host = stallAfterPlaying(engines)
        assertTrue("mpv gets it: ${engines.log}", engines.log.contains("mpv:${channel(6).streamUrl}"))
        assertFalse(engines.log.contains("exo-abandon"))
        // mpv never opens it either: the fresh budget ends it, with no second trip to ExoPlayer.
        advanceTimeBy(10_001)
        assertEquals("mpv-abandon", engines.log.last())
        assertEquals(1, engines.log.count { it.startsWith("exo:") })
        assertEquals(PlayerFailureReason.LIVE_NO_FALLBACK, host.events.last())
    }

    @Test
    fun `a rung climbed after the channel had opened is bounded by the give-up time again`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(41))
        runCurrent()
        val later = CompletableDeferred<String>().also { engines.exoLaterFailure = it }
        engines.exoWatch!!.complete(null) // opened: the alarm stands down
        advanceTimeBy(2_000)
        later.complete("played, then stalled for 18s without recovering")
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertFalse(c.liveOnExo.value)
        // mpv never opens it. Its own open timeout is 35 s; "Give up after" (10 s) ends it first.
        advanceTimeBy(10_000)
        assertEquals("mpv-abandon", engines.log.last())
        assertEquals(PlayerFailureReason.LIVE_NO_FALLBACK, host.events.last())
    }

    @Test
    fun `a saved copy that failed to start leaves playing directly at least the smallest budget`() {
        // 15 s budget, 12 s spent waiting for the copy: the direct play still gets 15 s, not 3 s.
        assertEquals(12_000L - 15_000L + 15_000L, LiveTuneController.budgetStartAfterFailedCopy(0L, 12_000L, 15_000L))
        // 60 s budget, 12 s spent: 48 s are left anyway, nothing moves.
        assertEquals(0L, LiveTuneController.budgetStartAfterFailedCopy(0L, 12_000L, 60_000L))
        // A playlist's own 10 s budget: never stretched past itself.
        assertEquals(12_000L, LiveTuneController.budgetStartAfterFailedCopy(0L, 12_000L, 10_000L))
        // "Never": no budget to protect.
        assertEquals(0L, LiveTuneController.budgetStartAfterFailedCopy(0L, 12_000L, LiveLadder.NO_BUDGET))
    }

    @Test
    fun `opening the channel ExoPlayer is previewing shows ExoPlayer at once`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.preview(channel(9), muted = true)
        runCurrent()
        assertFalse(c.liveOnExo.value)
        c.expectPromotion(channel(9))
        assertTrue("before the tune has run", c.liveOnExo.value)
    }

    @Test
    fun `an expected promotion no tune followed does not freeze the preview pane`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.preview(channel(9), muted = true)
        runCurrent()
        c.expectPromotion(channel(9))
        assertTrue(c.liveOnExo.value)
        c.preview(channel(11), muted = true)
        runCurrent()
        assertFalse(c.liveOnExo.value)
        assertTrue(engines.log.last().startsWith("exo:") && engines.log.last().endsWith("/11.ts"))
    }

    @Test
    fun `a channel whose ExoPlayer preview failed goes to the next engine without showing it`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.preview(channel(10), muted = true)
        runCurrent()
        engines.exoFailed = true
        c.expectPromotion(channel(10))
        assertFalse(c.liveOnExo.value)
        c.tune(channel(10))
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1_000)
        assertTrue(engines.log.any { it.startsWith("mpv:") })
        assertFalse("the failed preview is not promoted", engines.log.contains("exo-unmute"))
    }

    @Test
    fun `a late failure of a replaced tune changes nothing`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this)
        val c = controller(engines, host)
        c.tune(channel(6))
        runCurrent()
        val oldWatch = engines.exoWatch!!
        c.tune(channel(7))
        runCurrent()
        oldWatch.complete("late failure")
        advanceTimeBy(5_000)
        assertFalse(engines.log.any { it.startsWith("mpv:") })
        assertTrue(host.events.isEmpty())
    }

    @Test
    fun `handing the player to an archive cancels a live tune still in flight`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { sourceDelayMs = 100 }
        val c = controller(engines, host)
        c.tune(channel(8))
        advanceTimeBy(50)
        var archiveStarted = false
        c.launch {
            releaseForArchive()
            delay(10) // a catch-up resolving its archive URL
            archiveStarted = true
        }
        advanceTimeBy(5_000)
        assertTrue("the catch-up must survive its own release", archiveStarted)
        assertTrue("the live stream must not start over the archive", engines.log.isEmpty())
    }

    @Test
    fun `the engine button pins the choice and stays on that engine`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this)
        val c = controller(engines, host)
        c.tune(channel(9))
        runCurrent()
        c.toggleEngine()
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertEquals(listOf(true), host.pins)
        assertTrue(engines.log.contains("mpv:${channel(9).streamUrl}"))
        engines.mpvWatch!!.complete(MpvOutcome(opened = false, error = "nope"))
        advanceTimeBy(5_000)
        // "mpv only" for this tune: no hand-back to ExoPlayer, the failure stays on screen.
        assertEquals("mpv-abandon", engines.log.last())
        assertEquals(1, engines.log.count { it.startsWith("exo:") })
    }

    @Test
    fun `the engine button during an automatic hand-over to mpv leaves only ExoPlayer playing`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.tune(channel(13))
        runCurrent()
        engines.exoWatch!!.complete("boom")
        runCurrent() // the hand-over to mpv is now waiting for ExoPlayer's decoder
        assertFalse(c.liveOnExo.value)
        c.toggleEngine() // reads "on mpv", so it goes back to ExoPlayer
        advanceTimeBy(5_000)
        assertTrue(c.liveOnExo.value)
        assertFalse("the hand-over it replaced must never reach mpv", engines.log.any { it.startsWith("mpv:") })
        assertEquals(2, engines.log.count { it.startsWith("exo:") })
    }

    @Test
    fun `ExoPlayer still gets the channel after mpv fails on a one-session panel that is slow to release`() = runTest {
        LiveStreamQuirks.clearForTest()
        try {
            val engines = FakeEngines().apply { mpvReleaseTimesOut = true }
            LiveStreamQuirks.rememberSessionLimit(channel(22).streamUrl)
            val host = FakeHost(this).apply { preference = EnginePreference.MPV_FIRST; budgetSecs = 0 }
            val c = controller(engines, host)
            c.tune(channel(22))
            runCurrent()
            engines.mpvWatch!!.complete(MpvOutcome(opened = false, error = "nope"))
            advanceTimeBy(10_000)
            assertTrue(c.liveOnExo.value)
            assertTrue("ExoPlayer must be asked to play: ${engines.log}", engines.log.contains("exo:${channel(22).streamUrl}"))
        } finally {
            LiveStreamQuirks.clearForTest()
        }
    }

    @Test
    fun `a tune on mpv with nothing on ExoPlayer does not wait for a decoder`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { preference = EnginePreference.MPV_FIRST }
        val c = controller(engines, host)
        c.tune(channel(10))
        runCurrent()
        assertTrue(engines.log.contains("mpv:${channel(10).streamUrl}"))
    }

    @Test
    fun `a tune started before the settings are read waits for them instead of using defaults`() = runTest {
        val engines = FakeEngines()
        val stored = CompletableDeferred<EnginePreference>()
        val host = object : LiveTuneController.Host by FakeHost(this) {
            override suspend fun globalPreference() = stored.await()
        }
        val c = LiveTuneController(backgroundScope, engines, host)
        c.tune(channel(12))
        advanceTimeBy(1_000)
        assertTrue("nothing may open on a default while the store is unread", engines.log.isEmpty())
        stored.complete(EnginePreference.MPV_ONLY) // the store's first read lands: the user chose mpv
        runCurrent()
        assertEquals(listOf("mpv:${channel(12).streamUrl}"), engines.log)
    }

    @Test
    fun `pressing OK on the channel being previewed promotes it instead of rebuilding`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this)
        val c = controller(engines, host)
        c.preview(channel(11), muted = true)
        runCurrent()
        c.tune(channel(11))
        runCurrent()
        assertEquals(listOf("exo:${channel(11).streamUrl}", "exo-unmute"), engines.log)
    }

    @Test
    fun `on a one-session panel ExoPlayer opens only after mpv has released the previous channel`() = runTest {
        LiveStreamQuirks.clearForTest()
        try {
            val engines = FakeEngines().apply { mpvHasStream = true } // the previous channel plays on mpv
            LiveStreamQuirks.rememberSessionLimit(channel(20).streamUrl)
            val c = controller(engines, FakeHost(this))
            c.tune(channel(20))
            runCurrent()
            assertEquals(listOf("mpv-released", "exo-open"), engines.order)
        } finally {
            LiveStreamQuirks.clearForTest()
        }
    }

    @Test
    fun `hiding the app while a channel opens starts no engine, and the return tunes it again`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(30))
        runCurrent()
        val watch = engines.exoWatch!!
        assertTrue("a full-screen channel is brought back by the tuner", c.onHidden())
        engines.exoStop() // the engines free themselves in the same call
        watch.complete("ExoPlayer never opened it")
        advanceTimeBy(60_000)
        assertEquals("nothing may start behind the launcher", listOf("exo:${channel(30).streamUrl}"), engines.log)
        assertTrue(host.events.isEmpty())
        c.onVisible()
        runCurrent()
        assertEquals(2, engines.log.count { it == "exo:${channel(30).streamUrl}" })
        assertTrue(c.liveOnExo.value)
    }

    @Test
    fun `hiding the app during a hand-over to mpv keeps mpv closed`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.tune(channel(31))
        runCurrent()
        engines.exoWatch!!.complete("boom")
        runCurrent() // the hand-over to mpv is waiting for ExoPlayer's decoder
        c.onHidden()
        advanceTimeBy(5_000)
        assertFalse(engines.log.any { it.startsWith("mpv:") })
    }

    @Test
    fun `a tune asked for while the app is hidden opens only on return`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        assertFalse("nothing full screen, nothing to bring back", c.onHidden())
        c.tune(channel(32))
        advanceTimeBy(5_000)
        assertTrue(engines.log.isEmpty())
        c.onVisible()
        runCurrent()
        assertEquals(listOf("exo:${channel(32).streamUrl}"), engines.log)
    }

    @Test
    fun `a channel stopped while the app is hidden does not come back`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.tune(channel(33))
        runCurrent()
        c.onHidden()
        c.stop() // the relock check sealed its category
        c.onVisible()
        advanceTimeBy(5_000)
        assertEquals(1, engines.log.count { it.startsWith("exo:") })
    }

    @Test
    fun `the profile gate's discard ends the hidden state`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        c.tune(channel(34))
        runCurrent()
        c.stop()
        c.onHidden()
        c.discardBackgroundRestore()
        c.tune(channel(35))
        runCurrent()
        assertEquals("exo:${channel(35).streamUrl}", engines.log.last())
    }

    @Test
    fun `mpv losing a channel after playing offers it to ExoPlayer exactly once`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { preference = EnginePreference.MPV_FIRST; budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(36))
        runCurrent()
        engines.mpvWatch!!.complete(MpvOutcome(opened = true, error = null))
        advanceTimeBy(60_000) // long past the opening budget
        engines.mpvLaterFailure!!.complete("LostConnection")
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertTrue(c.liveOnExo.value)
        assertEquals(1, engines.log.count { it.startsWith("exo:") })
        engines.exoWatch!!.complete("ExoPlayer never opened it")
        advanceTimeBy(5_000)
        // Nothing left to try: ExoPlayer's failure stays on screen, with no second trip to mpv.
        assertEquals("exo-abandon", engines.log.last())
        assertEquals(1, engines.log.count { it.startsWith("exo:") })
        assertEquals(1, engines.log.count { it.startsWith("mpv:") })
    }

    @Test
    fun `mpv losing a channel the user put on mpv only stays on its error, then opens it again on mpv`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { preference = EnginePreference.MPV_ONLY }
        val c = controller(engines, host)
        c.tune(channel(37))
        runCurrent()
        engines.mpvWatch!!.complete(MpvOutcome(opened = true, error = null))
        runCurrent()
        engines.mpvLaterFailure!!.complete("LostConnection")
        advanceTimeBy(5_000)
        assertEquals(1, engines.log.count { it.startsWith("mpv:") })
        advanceTimeBy(LiveTuneController.RETUNE_FIRST_PAUSE_MS)
        assertEquals(2, engines.log.count { it.startsWith("mpv:") })
        assertFalse(engines.log.any { it.startsWith("exo:") })
        assertTrue(host.events.isEmpty())
    }

    @Test
    fun `a panel whose certificate ExoPlayer refused in an earlier run opens on mpv, once the lessons are loaded`() = runTest {
        LiveStreamQuirks.clearForTest()
        try {
            val stored = CompletableDeferred<String>()
            LiveStreamQuirks.startPersisting(backgroundScope, read = { stored.await() }, write = {})
            val engines = FakeEngines()
            val c = controller(engines, FakeHost(this))
            c.tune(channel(40))
            advanceTimeBy(1_000)
            assertTrue("nothing opens before the lessons are in", engines.log.isEmpty())
            val host = LiveStreamQuirks.hostKey(channel(40).streamUrl)
            stored.complete("UNTRUSTED_CERTIFICATE\t$host\t${System.currentTimeMillis()}")
            runCurrent()
            assertEquals(listOf("mpv:${channel(40).streamUrl}"), engines.log)
        } finally {
            LiveStreamQuirks.clearForTest()
        }
    }

    @Test
    fun `a portal that gives no link moves the tune on, with the channel being left silenced`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { stalker = true; links += "http://minted.invalid/1" }
        val c = controller(engines, host)
        c.tune(channel(50))
        runCurrent()
        assertEquals("exo:http://minted.invalid/1", engines.log.last())
        host.links += null // channel 51's link
        host.links += "http://minted.invalid/51" // what the next rung mints
        c.tune(channel(51))
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertTrue("the old channel is silenced before minting: ${engines.log}", "exo-mute" in engines.log)
        assertEquals(null, engines.exoUrl)
        assertEquals("mpv:http://minted.invalid/51", engines.log.last())
        assertEquals(PlayerFailureReason.LIVE_FALLBACK, host.events.last())
    }

    @Test
    fun `a portal that gives mpv no link moves the tune on to ExoPlayer`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply {
            stalker = true
            preference = EnginePreference.MPV_FIRST
            links += null
            links += "http://minted.invalid/52"
        }
        val c = controller(engines, host)
        c.tune(channel(52))
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertTrue(c.liveOnExo.value)
        assertEquals("exo:http://minted.invalid/52", engines.log.last())
    }

    @Test
    fun `no preview while a channel is full screen on mpv`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { preference = EnginePreference.MPV_FIRST }
        val c = controller(engines, host)
        c.tune(channel(53))
        runCurrent()
        c.preview(channel(54), muted = true)
        runCurrent()
        assertFalse(engines.log.any { it.startsWith("exo:") })
    }

    @Test
    fun `a Stalker preview the download guard blocks mints no link`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { stalker = true; downloadHolds = true; links += "http://minted.invalid/55" }
        val c = controller(engines, host)
        c.preview(channel(55), muted = true)
        runCurrent()
        assertEquals(0, host.resolveCalls)
        assertTrue(c.previewBlockedSingleSession.value)
        assertTrue(engines.log.isEmpty())
    }

    @Test
    fun `a zap during the playlist lookup never lets the old tune's alarm fire`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(56))
        advanceTimeBy(9_950) // channel 56 never opens; its alarm is due at 10 s
        host.sourceDelayMs = 200
        c.tune(channel(57))
        advanceTimeBy(150) // past the old alarm, still inside channel 57's lookup
        assertFalse(engines.log.contains("exo-abandon"))
        assertTrue(host.events.isEmpty())
    }

    @Test
    fun `a failed preview on a channel with ExoPlayer as its only rung opens on ExoPlayer again`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { preference = EnginePreference.EXO_ONLY }
        val c = controller(engines, host)
        c.preview(channel(58), muted = true)
        runCurrent()
        engines.exoFailed = true
        c.tune(channel(58))
        runCurrent()
        assertTrue(c.liveOnExo.value)
        assertEquals(2, engines.log.count { it == "exo:${channel(58).streamUrl}" })
        assertFalse(engines.log.contains("exo-abandon") || engines.log.contains("mpv-abandon"))
    }

    @Test
    fun `a preview of one entry is not promoted for another entry with the same address`() = runTest {
        val engines = FakeEngines()
        val c = controller(engines, FakeHost(this))
        val first = channel(59)
        val second = first.copy(id = 60, name = "ch60")
        c.preview(first, muted = true)
        runCurrent()
        c.tune(second)
        runCurrent()
        assertEquals(2, engines.log.count { it == "exo:${first.streamUrl}" })
        assertFalse(engines.log.contains("exo-unmute"))
    }

    @Test
    fun `on other panels the handover from mpv keeps its asynchronous stop`() = runTest {
        LiveStreamQuirks.clearForTest()
        val engines = FakeEngines().apply { mpvHasStream = true }
        val c = controller(engines, FakeHost(this))
        c.tune(channel(21))
        runCurrent()
        assertEquals(listOf("mpv-stop", "exo-open"), engines.order)
    }
}
