package chiro.core.config

import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.knownsecrets.KnownSecretsStore
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.pii.PiiDetector
import chiro.core.search.Embedder
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnvironmentTest {
    private val dir = Files.createTempDirectory("chiro-env")

    private fun secretFile(text: String) = Files.createTempFile(dir, "secret", "").also { it.writeText(text) }

    @Test
    fun `a secret comes from NAME or from the file NAME_FILE names, without its line break`() {
        val file = secretFile("key_fromafile\n")
        val env =
            Environment.of(
                mapOf(
                    "AWS_SECRET_ACCESS_KEY_FILE" to file.toString(),
                    "ANTHROPIC_API_KEY" to " sk-plain ",
                ),
            )
        assertEquals("key_fromafile", env["AWS_SECRET_ACCESS_KEY"])
        assertEquals("sk-plain", env["ANTHROPIC_API_KEY"])
        assertNull(env["AWS_SECRET_ACCESS_KEY_FILE"], "the file's name is consumed, so nothing reads it twice")
        assertEquals(emptyMap(), env.problems)
        assertEquals(listOf("ANTHROPIC_API_KEY", "AWS_SECRET_ACCESS_KEY"), env.secretsSet)
        // Which variable gave it, and from which file: what the Backups page shows, never the value.
        assertEquals("AWS_SECRET_ACCESS_KEY_FILE", env.via("AWS_SECRET_ACCESS_KEY"))
        assertEquals(file, env.file("AWS_SECRET_ACCESS_KEY"))
        assertEquals("ANTHROPIC_API_KEY", env.via("ANTHROPIC_API_KEY"))
        assertNull(env.file("ANTHROPIC_API_KEY"))
        assertNull(env.via("CHIRO_SECRETS_KEY"), "unset")
        // The Server page's source is via for a secret.
        assertEquals("AWS_SECRET_ACCESS_KEY_FILE", env.source("AWS_SECRET_ACCESS_KEY"))
        // Blank counts as unset, so a compose file's empty `NAME=` beside a NAME_FILE is fine.
        assertEquals(
            "key_fromafile",
            Environment.of(
                mapOf("AWS_SECRET_ACCESS_KEY" to "", "AWS_SECRET_ACCESS_KEY_FILE" to "$file"),
            )["AWS_SECRET_ACCESS_KEY"],
        )
    }

    @Test
    fun `both at once, an unreadable file and an empty one are problems, and the secret stays unset`() {
        val file = secretFile("key_fromafile")
        val both =
            Environment.of(
                mapOf("AWS_SECRET_ACCESS_KEY" to "key_plain", "AWS_SECRET_ACCESS_KEY_FILE" to "$file"),
            )
        assertNull(both["AWS_SECRET_ACCESS_KEY"])
        assertTrue(both.problems.getValue("AWS_SECRET_ACCESS_KEY").contains("both set"))

        val missing = Environment.of(mapOf("ANTHROPIC_API_KEY_FILE" to "$dir/nothing-here"))
        assertNull(missing["ANTHROPIC_API_KEY"])
        assertEquals(
            "ANTHROPIC_API_KEY_FILE: $dir/nothing-here cannot be read (there is no such file)",
            missing.problems["ANTHROPIC_API_KEY"],
        )

        val empty = Environment.of(mapOf("CHIRO_SECRETS_KEY_FILE" to "${secretFile("\n")}"))
        assertNull(empty["CHIRO_SECRETS_KEY"])
        assertTrue(empty.problems.getValue("CHIRO_SECRETS_KEY").endsWith("is empty"))
        // A problem names the variable and the file, never what is in it.
        assertFalse((both.problems.values + missing.problems.values).any { "key_" in it })
    }

    @Test
    fun `companions give their compose addresses unless the variable names another`() {
        val env =
            Environment.of(
                mapOf(
                    "CHIRO_COMPANIONS" to "ollama, PII,unknown",
                    "CHIRO_PII_URL" to "http://shared-pii:3000",
                ),
            )
        assertEquals("http://ollama:11434", env["CHIRO_OLLAMA_URL"])
        assertEquals("http://shared-pii:3000", env["CHIRO_PII_URL"])
        assertEquals(mapOf("ollama" to "http://ollama:11434", "pii" to "http://shared-pii:3000"), env.companions)
        assertEquals("the ollama companion", env.source("CHIRO_OLLAMA_URL"))
        assertEquals("CHIRO_PII_URL", env.source("CHIRO_PII_URL"))
        assertNull(env.source("CHIRO_EMBED_MODEL"))

        assertNotNull(Embedder.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "ollama")))
        assertNotNull(PiiDetector.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "pii")))
        assertNull(PiiDetector.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "")))
    }

    @Test
    fun `ntfy's variables are named while they are still set, and are read no more`() {
        val env = mapOf("CHIRO_NTFY_URL" to "http://ntfy/chiro", "CHIRO_NTFY_TOKEN_FILE" to "$dir/none")
        assertEquals(listOf("CHIRO_NTFY_URL", "CHIRO_NTFY_TOKEN_FILE"), Environment.ntfy(env))
        assertEquals(emptyMap(), Environment.of(env).problems)
        assertEquals(emptyList(), Environment.ntfy(mapOf("CHIRO_NTFY_TOKEN" to "")))
        assertEquals(emptyMap(), Environment.of(mapOf("CHIRO_COMPANIONS" to "ntfy")).companions)
    }

    @Test
    fun `the known-secrets key fails closed when both are set or its file cannot be read`() {
        val identity = Age.generateIdentity()
        val keyFile = secretFile("# created: today\n$identity\n")
        val list = dir.resolve("s.age").toString()
        assertNotNull(
            KnownSecretsStore.fromEnvironment(
                mapOf(
                    "CHIRO_SECRETS_KEY_FILE" to "$keyFile",
                    "CHIRO_SECRETS" to list,
                ),
            ),
        )
        assertFailsWith<KnownSecretsUnavailable> {
            KnownSecretsStore.fromEnvironment(
                mapOf("CHIRO_SECRETS_KEY" to identity, "CHIRO_SECRETS_KEY_FILE" to "$keyFile", "CHIRO_SECRETS" to list),
            )
        }
        // The list then counts as configured but broken: everything that needs it stops, nothing is sent.
        val source = KnownSecretsSource.fromEnvironment(mapOf("CHIRO_SECRETS_KEY_FILE" to "$dir/gone"))
        assertTrue(source.configured)
        assertFailsWith<KnownSecretsUnavailable> { source.current() }
    }

    @Test
    fun `a folder chiro cannot write is named with its owner and the fix`() {
        val folder = Files.createTempDirectory(dir, "vault")
        assertNull(Environment.unwritable(folder, "the vault folder"))
        assertNull(Environment.unwritable(dir.resolve("absent"), "the data folder"))
        folder.toFile().setWritable(false)
        try {
            val said = Environment.unwritable(folder, "the vault folder")
            // Running as root, every folder is writable; the message is checked where it is not.
            if (Files.isWritable(folder)) return
            assertNotNull(said)
            assertTrue(said.startsWith("chiro cannot write the vault folder $folder"))
        } finally {
            folder.toFile().setWritable(true)
        }
    }

    @Test
    fun `an unwritable folder's fix is a command for chiro's own user, and never root`() {
        val folder = dir.resolve("vault")

        fun said(
            owner: String?,
            self: String?,
            readOnly: Boolean = false,
        ) = Environment.unwritable(folder, "the vault folder", owner, self, readOnly)

        val rootOwned = said("0:0", "1000:1000")
        assertTrue("`sudo chown -R 1000:1000 <the folder mounted at $folder>`" in rootOwned, rootOwned)
        assertFalse("run chiro as" in rootOwned, rootOwned)
        val foreign = said("1026:100", "1000:1000")
        assertTrue("sudo chown -R 1000:1000" in foreign, foreign)
        assertTrue("or run chiro as 1026:100 (compose: CHIRO_UID and CHIRO_GID)" in foreign, foreign)
        // Its own folder without the write bit: another owner would not help.
        val own = said("1000:1000", "1000:1000")
        assertTrue("sudo chmod -R u+rwX" in own, own)
        // Root cannot write a read-only mount either; no chown to 0:0.
        assertTrue("mounted read-only" in said("1000:1000", "0:0", readOnly = true))
        assertFalse("0:0" in said("1000:1000", "0:0"))
    }
}
