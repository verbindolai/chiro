package chiro.core.approval

import chiro.core.plan.Plan
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NtfyNotifierTest {
    private class Push(
        val headers: Map<String, String>,
        val body: String,
    )

    private val pushes = mutableListOf<Push>()
    private var status = 200
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/topic") { ex ->
                pushes +=
                    Push(
                        ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                        ex.requestBody.readAllBytes().toString(Charsets.UTF_8),
                    )
                ex.sendResponseHeaders(status, -1)
                ex.close()
            }
            start()
        }

    @AfterTest
    fun stop() = server.stop(0)

    private fun notifier(vararg env: Pair<String, String>) =
        Notifier.fromEnvironment(mapOf("CHIRO_NTFY_URL" to "http://127.0.0.1:${server.address.port}/topic", *env))!!

    @Test
    fun `a push shows chiro's icon and opens chiro`() {
        val ntfy = notifier("CHIRO_PUBLIC_URL" to "https://chiro.example.test/")
        assertTrue(ntfy.test("chiro"))
        ntfy.notice("chiro: inbox", "A client added 2 documents to the inbox.", urgent = false, page = "/inbox")
        ntfy.planProposed(PLAN, "Desk")

        assertEquals(List(3) { "https://chiro.example.test/icon-192.png" }, pushes.map { it.headers["icon"] })
        assertEquals(
            listOf(
                "https://chiro.example.test",
                "https://chiro.example.test/inbox",
                "https://chiro.example.test/plans",
            ),
            pushes.map { it.headers["click"] },
        )
        assertEquals("Desk proposes 0 change(s). Tap to review.", pushes.last().body)
    }

    @Test
    fun `an instance with a name of its own shows its own icon`() {
        notifier("CHIRO_PUBLIC_URL" to "https://chiro.example.test", "CHIRO_APP_NAME" to "chiro-test").test("chiro")
        assertEquals("https://chiro.example.test/icon-named-192.png", pushes.single().headers["icon"])
    }

    @Test
    fun `without a usable address a push goes out with no icon and no link`() {
        for (env in listOf(emptyArray(), arrayOf("CHIRO_PUBLIC_URL" to "chiro.example.test"))) {
            pushes.clear()
            val ntfy = notifier(*env)
            assertTrue(ntfy.test("chiro"))
            ntfy.planProposed(PLAN, "Desk")
            pushes.forEach {
                assertNull(it.headers["icon"])
                assertNull(it.headers["click"])
            }
            assertEquals("Desk proposes 0 change(s). Review: chiro plans", pushes.last().body)
        }
    }

    @Test
    fun `a push that ntfy refuses is said`() {
        status = 403
        val said = mutableListOf<String>()
        val ntfy = NtfyNotifier("http://127.0.0.1:${server.address.port}/topic", log = { said += it })
        assertFalse(ntfy.test("chiro"))
        assertEquals(listOf("ntfy answered HTTP 403"), said)
    }
}

private val PLAN =
    Plan("01J00000000000000000000000", "client:desk", "2026-01-02T03:04:05Z", ops = emptyList(), before = emptyMap())
