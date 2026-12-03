package tv.own.owntv.core.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchSessionTest {

    private val quiet = 120_000L

    @Test
    fun `a held-back refresh waits for playback to stay stopped, not just to stop`() = runTest {
        val session = WatchSession()
        session.open(1)
        var released = false
        backgroundScope.launch { session.awaitQuiet(quiet); released = true }
        runCurrent()

        // Leaving the player to pick another channel: stopped for a moment, then playing again.
        session.close(1)
        advanceTimeBy(30_000)
        runCurrent()
        assertFalse(released)
        session.open(2)
        advanceTimeBy(quiet)
        runCurrent()
        assertFalse(released)

        // Stopped for good: released once the whole quiet spell has passed.
        session.close(2)
        advanceTimeBy(quiet - 1_000)
        runCurrent()
        assertFalse(released)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(released)
    }

    @Test
    fun `nothing playing for the whole spell releases it`() = runTest {
        val session = WatchSession()
        var released = false
        backgroundScope.launch { session.awaitQuiet(quiet); released = true }
        advanceTimeBy(quiet + 1)
        runCurrent()
        assertTrue(released)
    }


    @Test
    fun `a playlist held by two owners stays watched until both have closed`() {
        // A film on playlist 1, then a live channel on the same playlist: the live session opens
        // before the film's closes.
        val session = WatchSession()
        session.open(1)
        session.open(1)
        session.close(1)
        assertTrue(session.isWatching(1))
        session.close(1)
        assertFalse(session.isWatching(1))
        assertEquals(emptySet<Long>(), session.watching.value)
    }

    @Test
    fun `closing a session that was never opened changes nothing`() {
        val session = WatchSession()
        session.close(1)
        session.open(1)
        assertTrue(session.isWatching(1))
        session.close(2)
        assertEquals(setOf(1L), session.watching.value)
    }

    @Test
    fun `closeAll ends every session however many were opened`() {
        val session = WatchSession()
        session.open(1)
        session.open(1)
        session.open(2)
        session.closeAll()
        assertEquals(emptySet<Long>(), session.watching.value)
        session.open(1)
        session.close(1)
        assertFalse(session.isWatching(1))
    }
}
