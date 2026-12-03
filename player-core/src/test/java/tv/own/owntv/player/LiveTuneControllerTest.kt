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
            exoFailed = false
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
    }

    private class FakeHost(private val scope: TestScope) : LiveTuneController.Host {
        var preference = EnginePreference.EXO_FIRST
        var budgetSecs = 30
        var sourceDelayMs = 0L
        /** The channel's playlist; null for none, as most tests need. */
        var source: SourceEntity? = null
        val pins = mutableListOf<Boolean>()
        val events = mutableListOf<PlayerFailureReason>()

        override suspend fun sourceOf(sourceId: Long): SourceEntity? {
            if (sourceDelayMs > 0) delay(sourceDelayMs)
            return source
        }
        override fun needsResolve(source: SourceEntity?) = false
        override suspend fun resolve(source: SourceEntity, cmd: String): String? = null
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

    /** An Xtream playlist with "Prefer HLS" on: every `.ts` channel also has an `.m3u8`. */
    private val preferHls = SourceEntity(
        id = 1,
        name = "X",
        type = tv.own.owntv.core.model.SourceType.XTREAM,
        url = "http://tune-controller-test.invalid",
        preferHls = true,
    )

    private fun hls(channel: ChannelEntity) = channel.streamUrl.removeSuffix(".ts") + ".m3u8"

    private fun TestScope.controller(engines: FakeEngines, host: FakeHost) =
        LiveTuneController(backgroundScope, engines, host)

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

    /** A channel plays, its ladder budget runs out, then it stalls for good with nothing left to try. */
    private fun TestScope.stallAfterPlayingWithNoFallback(
        engines: FakeEngines,
        host: FakeHost = FakeHost(this).apply { budgetSecs = 10 },
    ): LiveTuneController {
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

    @Test
    fun `with nothing left to try, ExoPlayer's own reconnects are left running`() = runTest {
        val engines = FakeEngines().apply { exoStillReconnecting = true }
        stallAfterPlayingWithNoFallback(engines)
        assertFalse(engines.log.contains("exo-abandon"))
    }

    @Test
    fun `with nothing left to try and ExoPlayer out of reconnects, the tune is abandoned`() = runTest {
        val engines = FakeEngines()
        stallAfterPlayingWithNoFallback(engines)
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
        val host = FakeHost(this).apply { budgetSecs = 10 }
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
        stallAfterPlayingWithNoFallback(engines)
        assertTrue(engines.log.any { it.startsWith("mpv:") })
        assertFalse(engines.log.contains("exo-abandon"))
    }

    @Test
    fun `a channel ExoPlayer gives up on hours after it opened goes to mpv, and the ladder still ends`() = runTest {
        val engines = FakeEngines()
        val host = FakeHost(this).apply { budgetSecs = 10 }
        val c = controller(engines, host)
        c.tune(channel(41))
        runCurrent()
        val later = CompletableDeferred<String>().also { engines.exoLaterFailure = it }
        engines.exoWatch!!.complete(null)
        advanceTimeBy(5 * 60 * 60_000L) // hours into the programme: the opening budget is long spent
        // ExoPlayer's own verdict (a slideshow, a third frozen picture): failed, and not reconnecting.
        engines.exoFailed = true
        later.complete("ExoPlayer gave up mid-stream: frames dropped faster than shown")
        advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
        assertFalse(c.liveOnExo.value)
        assertTrue(engines.log.contains("mpv:${channel(41).streamUrl}"))
        assertFalse(engines.log.contains("exo-abandon"))
        // Each rung at most once: mpv failing too ends the tune.
        engines.mpvWatch!!.complete(MpvOutcome(opened = false, error = "nope"))
        runCurrent()
        assertEquals("mpv-abandon", engines.log.last())
        assertEquals(listOf(PlayerFailureReason.LIVE_FALLBACK, PlayerFailureReason.LIVE_NO_FALLBACK), host.events)
    }

    @Test
    fun `after playing, ExoPlayer's give-up goes to the other engine first and teaches no format lesson`() = runTest {
        LiveStreamQuirks.clearForTest()
        try {
            val engines = FakeEngines()
            val host = FakeHost(this).apply { budgetSecs = 10; source = preferHls }
            val c = controller(engines, host)
            c.tune(channel(42))
            runCurrent()
            assertEquals("exo:${hls(channel(42))}", engines.log.last())
            val later = CompletableDeferred<String>().also { engines.exoLaterFailure = it }
            engines.exoWatch!!.complete(null)
            advanceTimeBy(60_000)
            engines.exoFailed = true
            later.complete("ExoPlayer gave up mid-stream: picture frozen")
            advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1)
            assertTrue(engines.log.any { it.startsWith("mpv:") })
            assertFalse("ExoPlayer's TS rung must not come first", engines.log.contains("exo:${channel(42).streamUrl}"))
            assertFalse(LiveStreamQuirks.lacksHlsVariant(channel(42).streamUrl))
        } finally {
            LiveStreamQuirks.clearForTest()
        }
    }

    @Test
    fun `an ExoPlayer failure before its first frame still walks the format ladder`() = runTest {
        LiveStreamQuirks.clearForTest()
        try {
            val engines = FakeEngines()
            val host = FakeHost(this).apply { source = preferHls }
            val c = controller(engines, host)
            c.tune(channel(43))
            runCurrent()
            engines.exoFailed = true
            engines.exoWatch!!.complete("ExoPlayer error before first frame")
            advanceTimeBy(1_000)
            // Never opened: the same engine's TS rung is next, as it always was.
            assertEquals("exo:${channel(43).streamUrl}", engines.log.last())
        } finally {
            LiveStreamQuirks.clearForTest()
        }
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
    fun `on other panels the handover from mpv keeps its asynchronous stop`() = runTest {
        LiveStreamQuirks.clearForTest()
        val engines = FakeEngines().apply { mpvHasStream = true }
        val c = controller(engines, FakeHost(this))
        c.tune(channel(21))
        runCurrent()
        assertEquals(listOf("mpv-stop", "exo-open"), engines.order)
    }
}
