package chiro.server

import chiro.core.config.DataDir
import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import io.ktor.client.HttpClient
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

/** A browser signed in as the vault's owner, for the owner API's tests. */
internal class OwnerBrowser(
    val client: HttpClient,
    val csrf: String,
) {
    suspend fun get(path: String): HttpResponse = client.get(path)

    suspend fun post(
        path: String,
        body: String = "{}",
    ): HttpResponse =
        client.post(path) {
            contentType(ContentType.Application.Json)
            header("X-Chiro-CSRF", csrf)
            setBody(body)
        }

    suspend fun put(
        path: String,
        body: String,
    ): HttpResponse =
        client.put(path) {
            contentType(ContentType.Application.Json)
            header("X-Chiro-CSRF", csrf)
            setBody(body)
        }

    suspend fun delete(path: String): HttpResponse = client.delete(path) { header("X-Chiro-CSRF", csrf) }

    /** The answer of a GET as JSON, after checking it is 200. */
    suspend fun json(path: String): JsonElement = parsed(get(path))

    /** The answer of a POST as JSON, after checking it is 200. */
    suspend fun postJson(
        path: String,
        body: String = "{}",
    ): JsonElement = parsed(post(path, body))

    companion object {
        suspend fun parsed(response: HttpResponse): JsonElement {
            val text = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, text)
            return Json.parseToJsonElement(text)
        }
    }
}

/**
 * A browser signed in as the owner: a passkey in the store and a session it started, as a
 * passkey assertion leaves them (PasskeyTest drives the WebAuthn ceremony itself). Over the test
 * engine's `http://localhost`, the session cookie is `chiro_session_80`.
 */
internal suspend fun ApplicationTestBuilder.signedIn(
    vault: Path,
    /** The server's data folder, when the test gave it one: its passkeys lie there. */
    data: Path? = DataDir.locate(),
): OwnerBrowser {
    val store = Passkeys.of(vault, data = data)
    val passkey =
        Passkey("test-" + UUID.randomUUID(), "Test passkey", credential = "", created = Instant.now().toString())
    store.add(passkey)
    val token = store.startSession(passkey, "Test browser")
    val client =
        createClient {
            followRedirects = false
            install(DefaultRequest) { header(HttpHeaders.Cookie, "chiro_session_80=$token") }
        }
    val session = Json.parseToJsonElement(client.get("/api/session").bodyAsText()).jsonObject
    assertEquals("true", session["signedIn"]!!.jsonPrimitive.content, session.toString())
    return OwnerBrowser(client, session["csrf"]!!.jsonPrimitive.content)
}

/**
 * A browser signed in with a passkey of [authenticator], enrolled through a link from the
 * server's shell: for what a session alone may not do, [touch] gives the passkey's answer.
 */
internal suspend fun ApplicationTestBuilder.signedInWith(
    authenticator: SoftAuthenticator,
    vault: Path,
    name: String = "Laptop",
    data: Path? = DataDir.locate(),
): OwnerBrowser {
    val code = Passkeys.of(vault, data = data).enrollCode(name)
    val client =
        createClient {
            install(HttpCookies)
            followRedirects = false
        }

    suspend fun send(
        path: String,
        body: JsonObject,
    ): JsonObject {
        val response =
            client.post(path) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        return OwnerBrowser.parsed(response).jsonObject
    }
    val options = send("/api/passkeys/enroll/options", buildJsonObject { put("code", code) })
    send(
        "/api/passkeys/enroll",
        buildJsonObject {
            put("ceremony", options["ceremony"]!!)
            put("code", code)
            put("credential", authenticator.create(options["publicKey"]!!.jsonObject))
        },
    )
    val session = Json.parseToJsonElement(client.get("/api/session").bodyAsText()).jsonObject
    return OwnerBrowser(client, session["csrf"]!!.jsonPrimitive.content)
}

/**
 * The touch chiro asks for before [purpose] (`add`, `link`), answered by [authenticator]: what
 * the browser sends as `confirm`.
 */
internal suspend fun OwnerBrowser.touch(
    authenticator: SoftAuthenticator,
    purpose: String,
): JsonObject {
    val asked = postJson("/api/passkeys/confirm/options", """{"purpose":"$purpose"}""").jsonObject
    return buildJsonObject {
        put("ceremony", asked["ceremony"]!!)
        put("credential", authenticator.get(asked["publicKey"]!!.jsonObject))
    }
}

internal val JsonElement.obj: JsonObject get() = jsonObject

internal fun JsonElement.str(key: String): String? =
    jsonObject[key]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }
