package chiro.core.owner

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** How long a browser stays signed in. */
class PasskeySessionsTest {
    private val root = createTempDirectory("chiro-sessions")
    private val clock = MovingClock(Instant.parse("2026-01-05T08:00:00Z"))
    private val passkeys = Passkeys(root, clock)
    private val passkey =
        Passkey(id = "laptop-passkey", name = "Laptop", credential = "", created = clock.now.toString())

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun signIn(): String {
        passkeys.add(passkey)
        return passkeys.startSession(passkey)
    }

    @Test
    fun `a session ends after a day without use`() {
        val token = signIn()
        clock.now += Duration.ofDays(1)
        assertNotNull(passkeys.session(token))
        clock.now += Duration.ofDays(1) + Duration.ofSeconds(1)
        assertEquals(emptyList(), passkeys.sessions())
        assertNull(passkeys.session(token))
    }

    @Test
    fun `a session in daily use ends after seven days`() {
        val token = signIn()
        repeat(7) {
            clock.now += Duration.ofDays(1)
            assertNotNull(passkeys.session(token))
        }
        clock.now += Duration.ofSeconds(1)
        assertEquals(emptyList(), passkeys.sessions())
        assertNull(passkeys.session(token))
    }

    private class MovingClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now
    }
}
