package tv.own.owntv.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchSessionTest {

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
