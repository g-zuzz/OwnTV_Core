package tv.own.owntv.core.stalker

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * The endpoint probe on a portal whose API is not the first candidate: the first handshake walks the
 * candidates, a later one (a session expiring) starts at the one that answered.
 */
class StalkerHandshakeOrderTest {

    private val portal = "http://portal/c/"
    private val first = "http://portal/portal.php"
    private val second = "http://portal/stalker_portal/server/load.php"

    /** Answers only on the endpoints in [answering]; records every endpoint asked. */
    private class FakeClient(var answering: Set<String>) : StalkerClient(okhttp3.OkHttpClient()) {
        val asked = mutableListOf<String>()
        override suspend fun handshake(apiBase: String, mac: String, userAgent: String?, onLanded: (String) -> Unit): String {
            asked += apiBase
            if (apiBase !in answering) throw IOException("HTTP 404")
            return "token"
        }
    }

    @Test fun `a re-handshake starts at the endpoint that answered last time`() = runBlocking {
        val client = FakeClient(setOf(second))
        assertEquals(second, client.resolveHandshake(portal, "00:1A:79:AA:BB:CC").apiBase)
        assertEquals(listOf(first, second), client.asked)

        client.asked.clear()
        assertEquals(second, client.resolveHandshake(portal, "00:1A:79:AA:BB:CC").apiBase)
        assertEquals(listOf(second), client.asked)
    }

    @Test fun `the other candidates still follow when that endpoint stops answering`() = runBlocking {
        val client = FakeClient(setOf(second))
        client.resolveHandshake(portal, "00:1A:79:AA:BB:CC")
        client.answering = setOf(first)
        client.asked.clear()
        assertEquals(first, client.resolveHandshake(portal, "00:1A:79:AA:BB:CC").apiBase)
        assertEquals(listOf(second, first), client.asked)
    }
}
