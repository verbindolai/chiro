package chiro.core.gateway

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.approval.Notifier
import chiro.core.clients.ClientRegistry
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Approvals: a request you approve once, for an hour, or deny; bound to the client's token. */
class ApprovalFlowTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-approvals").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val approvals = Approvals.of(vault)
    private val pushed = mutableListOf<Pair<ApprovalRequest, String>>()
    private val gateway =
        Gateway(
            service,
            approvals = approvals,
            notifier = Notifier { r, link -> pushed += r to link },
            publicUrl = "http://chiro.test:8090",
        )
    private val agent =
        ClientRegistry
            .of(service.snapshot!!)
            .clients
            .single { it.name.startsWith("Lokaler Agent") }
            .copy(tierLimit = "ask")
    private val policies = Policies.of(service.snapshot!!)!!
    private val resolver = TierResolver(policies, service.snapshot!!.folderNotes)
    private val filed =
        service.snapshot!!.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                it.meta.id != null
        }
    private val ask =
        filed
            .filter {
                resolver.resolve(it).effective == "ask" && it.meta.flags.isEmpty()
            }.map { it.meta.id!! }
    private val flagged =
        filed
            .filter {
                it.meta.flags.isNotEmpty() && resolver.resolve(it).effective != "sealed"
            }.map { it.meta.id!! }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun read(
        id: String,
        client: chiro.core.clients.ApiClient = agent,
    ) = gateway.call(client, Gateway.GET_DOCUMENT, JsonObject(mapOf("id" to JsonPrimitive(id))))

    private fun approvalOf(out: ToolOutput) =
        Json
            .parseToJsonElement(out.text)
            .jsonObject["approval"]!!
            .jsonPrimitive.content

    @Test
    fun `a waiting document asks once, and an approval releases exactly one read`() {
        val first = read(ask[0])
        assertFalse("<<<chiro-document" in first.text)
        val id = approvalOf(first)
        assertEquals("http://chiro.test:8090/approvals/$id", first.approval!!.url)
        assertEquals(1, pushed.size)
        assertTrue(pushed.single().second.startsWith("http://chiro.test:8090/approvals/$id?key="))
        // Asking again waits on the same request and pushes nothing new.
        assertEquals(id, approvalOf(read(ask[0])))
        assertEquals(1, pushed.size)
        assertEquals(
            Gateway.APPROVAL_REQUIRED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
        assertEquals(
            id,
            service
                .audit()!!
                .read()
                .last()
                .approval,
        )

        approvals.decide(id, approve = true)
        val released = read(ask[0])
        assertTrue("<<<chiro-document" in released.text)
        val record = service.audit()!!.read().last()
        assertEquals(Gateway.APPROVED, record.decision)
        assertEquals(id, record.approval)
        // Spent: the next read asks again.
        assertFalse("<<<chiro-document" in read(ask[0]).text)
        assertEquals(2, pushed.size)
    }

    @Test
    fun `an hour's grant covers the client's other documents, not flagged ones, and not another token`() {
        val id = approvalOf(read(ask[0]))
        approvals.decide(id, approve = true, scope = ApprovalRequest.HOUR)
        ask.forEach { assertTrue("<<<chiro-document" in read(it).text, it) }
        val rotated = agent.copy(tokenSha256 = "0".repeat(64))
        assertFalse("<<<chiro-document" in read(ask[1], rotated).text)
        if (flagged.isNotEmpty()) {
            val waiting = read(flagged[0])
            assertFalse("<<<chiro-document" in waiting.text)
            assertFailsWith<IllegalArgumentException> {
                approvals.decide(approvalOf(waiting), approve = true, scope = ApprovalRequest.HOUR)
            }
        }
    }

    @Test
    fun `a denial is the answer until the request expires`() {
        val id = approvalOf(read(ask[0]))
        approvals.decide(id, approve = false)
        val out = read(ask[0])
        assertTrue(out.isError)
        assertEquals(Gateway.DENIED_MESSAGE, out.text)
        assertEquals(
            Gateway.DENIED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
        assertEquals(null, approvals.payload(id))
    }

    @Test
    fun `an hour you end early makes its client ask again, and leaves another client's alone`() {
        val other = agent.copy(id = "01JDX7B2K9Q4M8R6T1V3W5Y7Z9", name = "Another agent", tokenSha256 = "1".repeat(64))
        for (client in listOf(agent, other)) {
            approvals.decide(approvalOf(read(ask[0], client)), approve = true, scope = ApprovalRequest.HOUR)
            assertTrue("<<<chiro-document" in read(ask[1], client).text)
        }
        assertEquals(listOf(agent, other), approvals.hours(listOf(agent, other)).map { it.first })
        // Only an hour that still holds counts: not one of a former token, nor of a revoked client.
        assertEquals(emptyList(), approvals.hours(listOf(agent.copy(tokenSha256 = "2".repeat(64)))))
        assertEquals(null, approvals.endHour(agent.copy(revoked = "2026-01-01")))

        assertEquals(agent.id, approvals.endHour(agent)!!.client)
        assertEquals(null, approvals.endHour(agent))
        assertEquals(listOf(other), approvals.hours(listOf(agent, other)).map { it.first })
        // The document the hour was given with asks again too.
        for (doc in ask.take(2)) assertFalse("<<<chiro-document" in read(doc).text)
        assertTrue("<<<chiro-document" in read(ask[1], other).text)
    }

    @Test
    fun `what waits needs no answer while an hour covers it, and needs one again once that ends`() {
        val (first, second) = ask.take(2).map { approvalOf(read(it)) }
        approvals.decide(first, approve = true, scope = ApprovalRequest.HOUR)
        assertEquals(listOf(second), approvals.pending().map { it.id })
        assertEquals(emptyList(), approvals.unanswered())
        approvals.endHour(agent)
        assertEquals(listOf(second), approvals.unanswered().map { it.id })
    }

    @Test
    fun `an hour's grant does not undo a denial`() {
        approvals.decide(approvalOf(read(ask[0])), approve = false)
        approvals.decide(approvalOf(read(ask[1])), approve = true, scope = ApprovalRequest.HOUR)
        assertTrue("<<<chiro-document" in read(ask[1]).text)
        // The document denied before stays denied while the hour runs.
        assertEquals(Gateway.DENIED_MESSAGE, read(ask[0]).text)
    }

    @Test
    fun `a denial holds for every page of the document, until you give an hour with that document`() {
        fun asked(
            doc: String,
            pages: String,
        ) = approvals
            .create(
                agent.id,
                agent.name,
                agent.tokenSha256,
                doc,
                pages,
                "ask",
                listOf("tier ask"),
                false,
                "$doc $pages",
            ).first.id

        fun covers(doc: String) = approvals.hourGrantFor(agent.id, agent.tokenSha256, doc) != null

        approvals.decide(asked("A", "1-2"), approve = false)
        approvals.decide(asked("B", "1"), approve = true, scope = ApprovalRequest.HOUR)
        assertTrue(covers("B"))
        assertTrue(covers("C"))
        assertFalse(covers("A"))
        // Your newer answer, given with the document itself, counts.
        approvals.decide(asked("A", "3"), approve = true, scope = ApprovalRequest.HOUR)
        assertTrue(covers("A"))
    }

    @Test
    fun `the push's key opens its own request until it is decided, and pairs nothing`() {
        val out = read(ask[0])
        val id = approvalOf(out)
        val key = pushed.single().second.substringAfter("key=")
        assertTrue(approvals.keyFits(id, key))
        assertTrue(approvals.keyFits(id, key)) // opening it twice is fine
        assertFalse(approvals.keyFits(id, key + "x"))
        assertFalse(approvals.keyFits(approvalOf(read(ask[1])), key)) // not another request's
        val payload = approvals.payload(id)!!
        approvals.decide(id, approve = true)
        assertFalse(approvals.keyFits(id, key))
        assertTrue(payload in read(ask[0]).text)
    }
}
