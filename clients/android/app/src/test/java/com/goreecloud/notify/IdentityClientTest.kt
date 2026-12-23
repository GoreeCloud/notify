package com.goreecloud.notify

import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.signin.Access
import com.goreecloud.notify.signin.Grant
import com.goreecloud.notify.signin.GrantStore
import com.goreecloud.notify.signin.Identity
import com.goreecloud.notify.signin.IdentityClient
import com.goreecloud.notify.signin.PendingSignIn
import com.goreecloud.notify.signin.SignInException
import com.goreecloud.notify.signin.SignInProblem
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** A stand-in for Notify and Identity on this computer, with throwaway keys. */
class IdentityClientTest {
    private val pool = Executors.newCachedThreadPool()
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = pool }
    private val base = "http://127.0.0.1:${http.address.port}"
    private val issuer = "$base/realms/family"
    private val server = ServerAddress.parse("$base/notify", true)!!
    private val redirect = "com.goreecloud.notify:/signed-in"
    private var clock = System.currentTimeMillis()
    private val client = IdentityClient(URI(redirect), { clock }, allowLocalHttp = true)

    private var resource = JSONObject("""{"resource":"$base/notify","authorization_servers":["$issuer"]}""")
    private var metadata = JSONObject().put("issuer", issuer).put("authorization_endpoint", "$issuer/auth").put("token_endpoint", "$issuer/token")
        .put("revocation_endpoint", "$issuer/revoke").put("jwks_uri", "$issuer/certs")
    private var signing = key
    private var claims: (JWTClaimsSet.Builder) -> JWTClaimsSet.Builder = { it }
    private var nonce = ""
    private var answer: (Map<String, String>) -> Pair<Int, String> = { 200 to tokens() }
    private val asked = CopyOnWriteArrayList<Map<String, String>>()

    @Before fun open() {
        http.createContext("/") { exchange ->
            val (code, body) = when (exchange.requestURI.path) {
                "/.well-known/oauth-protected-resource/notify" -> 200 to resource.toString()
                "/realms/family/.well-known/openid-configuration" -> 200 to metadata.toString()
                "/realms/family/certs" -> 200 to JWKSet(key.toPublicJWK()).toString()
                "/realms/family/token", "/realms/family/revoke" -> {
                    val form = exchange.requestBody.readBytes().decodeToString().split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                    asked += form + ("path" to exchange.requestURI.path) + ("authorization" to (exchange.requestHeaders.getFirst("Authorization") ?: "none"))
                    if (exchange.requestURI.path.endsWith("revoke")) 200 to "" else answer(form)
                }
                else -> 404 to "{}"
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        http.start()
    }

    @After fun close() {
        http.stop(0)
        pool.shutdownNow()
    }

    private fun tokens(refresh: String? = "refresh-1", access: String = "access-1"): String {
        val now = System.currentTimeMillis()
        val built = claims(
            JWTClaimsSet.Builder().issuer(issuer).subject("person-1").audience("notify-android").claim("azp", "notify-android").claim("nonce", nonce)
                .claim("preferred_username", "alex").issueTime(Date(now)).expirationTime(Date(now + 60_000)),
        ).build()
        val id = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(), built).apply { sign(RSASSASigner(signing)) }
        return JSONObject().put("access_token", access).put("token_type", "Bearer").put("expires_in", 60).put("refresh_token", refresh).put("id_token", id.serialize()).toString()
    }

    private fun begin(): Pair<Map<String, String>, PendingSignIn> {
        val (address, pending) = client.begin(server, "Phone", client.discover(server))
        assertTrue(address.toString().startsWith("$issuer/auth?"))
        nonce = pending.nonce
        return address.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") } to pending
    }

    private fun back(pending: PendingSignIn, more: String = "code=c1") = URI("$redirect?$more&state=${pending.state}")
    private fun problem(block: () -> Unit) = assertThrows(SignInException::class.java, block).problem

    @Test fun signsIn() {
        val (query, pending) = begin()
        assertEquals("code", query["response_type"])
        assertEquals("notify-android", query["client_id"])
        assertEquals(redirect, query["redirect_uri"])
        assertNull(query["prompt"])
        assertTrue(client.begin(server, "Phone", pending.identity, ask = true).first.query.contains("prompt=login"))
        assertEquals("S256", query["code_challenge_method"])
        assertEquals(setOf("openid", "offline_access", "notify.inbox.read", "notify.consents.manage", "notify.devices.use"), query["scope"]!!.split(' ').toSet())
        val restored = PendingSignIn.of(JSONObject(pending.toJson().toString()))
        assertEquals("survives the app being closed", pending, restored)

        val grant = client.finish(restored, back(pending))
        val form = asked.single()
        assertEquals(listOf("authorization_code", "c1", redirect, "notify-android", "none"), listOf("grant_type", "code", "redirect_uri", "client_id", "authorization").map(form::get))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(form["code_verifier"]!!.toByteArray()))
        assertEquals("the verifier belongs to the challenge", query["code_challenge"], challenge)
        assertEquals(listOf("person-1", "alex", "access-1", "refresh-1", clock + 60_000), listOf(grant.subject, grant.account, grant.accessToken, grant.refreshToken, grant.expires))
        assertEquals(grant, Grant.of(JSONObject(grant.toJson().toString())))
        assertFalse((grant.toString() + pending.toString()).contains(Regex("access-1|refresh-1|${pending.verifier}")))
    }

    @Test fun refusesAnswersThatAreNotOurs() {
        val (_, pending) = begin()
        assertEquals(SignInProblem.Expired, problem { client.finish(pending, URI("$redirect?code=c1&state=other")) })
        assertEquals(SignInProblem.Expired, problem { client.finish(pending, URI("$redirect?code=c1")) })
        assertEquals(SignInProblem.Refused, problem { client.finish(pending, back(pending, "code=c1&iss=https%3A%2F%2Fevil.example")) })
        assertEquals(SignInProblem.Refused, problem { client.finish(pending, back(pending, "x=y")) })
        assertEquals(SignInProblem.Cancelled, problem { client.finish(pending, back(pending, "error=access_denied")) })
        assertEquals(SignInProblem.Refused, problem { client.finish(pending, back(pending, "error=server_error")) })
        clock += IdentityClient.LIFETIME_MS + 1
        assertEquals(SignInProblem.Expired, problem { client.finish(pending, back(pending)) })
        assertTrue("nothing was sent to Identity", asked.isEmpty())
    }

    @Test fun refusesTokensThatDoNotProveThePerson() {
        val (_, pending) = begin()
        val wrong = listOf<Pair<String, () -> Unit>>(
            "signature" to { signing = RSAKeyGenerator(2048).keyID(key.keyID).generate() },
            "nonce" to { claims = { it.claim("nonce", "other") } },
            "issuer" to { claims = { it.issuer("https://evil.example") } },
            "audience" to { claims = { it.audience("another-app") } },
            "time" to { claims = { it.expirationTime(Date(0)) } },
        )
        for ((name, change) in wrong) {
            signing = key
            claims = { it }
            change()
            assertEquals(name, SignInProblem.Refused, problem { client.finish(pending, back(pending)) })
        }
        signing = key
        claims = { it }
        answer = { 200 to tokens(refresh = null) }
        assertEquals("no refresh token", SignInProblem.Refused, problem { client.finish(pending, back(pending)) })
        answer = { 400 to """{"error":"invalid_grant"}""" }
        assertEquals("used code", SignInProblem.Refused, problem { client.finish(pending, back(pending)) })
        answer = { 200 to "<html>" }
        assertEquals("nonsense", SignInProblem.Refused, problem { client.finish(pending, back(pending)) })
    }

    @Test fun usesOnlyTheIssuerThatItsServerNames() {
        fun refused(label: String) = assertEquals(label, SignInProblem.NotSupported, problem { client.discover(server) })
        val good = resource.toString()
        for ((label, text) in listOf(
            "another server's document" to good.replace("$base/notify", "https://notify.example.org"),
            "no issuer" to """{"resource":"$base/notify"}""",
            "two issuers" to """{"resource":"$base/notify","authorization_servers":["$issuer","$issuer"]}""",
            "unencrypted issuer" to """{"resource":"$base/notify","authorization_servers":["http://identity.example.org/realms/family"]}""",
        )) { resource = JSONObject(text); refused(label) }
        resource = JSONObject(good)
        for (name in listOf("issuer", "authorization_endpoint", "token_endpoint", "revocation_endpoint", "jwks_uri")) {
            val before = metadata.getString(name)
            for (value in listOf("https://evil.example/realms/family/x", "$issuer.evil.example/x", null)) {
                metadata.put(name, value)
                refused("$name $value")
            }
            metadata.put(name, before)
        }
        assertEquals("$issuer/token", client.discover(server).token)
        assertEquals(SignInProblem.NotSupported, problem { client.discover(ServerAddress.parse(base, true)!!) })
    }

    private inner class Store(override var grant: Grant?) : GrantStore

    private fun grant(expires: Long) = Grant(Identity(issuer, "$issuer/auth", "$issuer/token", "$issuer/revoke", "$issuer/certs"), "person-1", "alex", "access-0", expires, "refresh-0")
    private fun access(store: Store) = Access(store, client::renew) { clock }

    @Test fun renewsOnceAndKeepsTheNewRefreshToken() {
        val store = Store(grant(clock + 60_000))
        val access = access(store)
        assertEquals("access-0", access.token())
        assertTrue(asked.isEmpty())
        clock += 50_000
        val results = CopyOnWriteArrayList<String?>()
        (1..8).map { thread { results += access.token() } }.forEach { it.join() }
        assertEquals("eight at once", List(8) { "access-1" }, results)
        assertEquals("one renewal", listOf("refresh-0"), asked.map { it["refresh_token"] })
        assertEquals("refresh-1", store.grant!!.refreshToken)
        assertTrue("already replaced by someone else", access.replace("access-0"))
        assertEquals(1, asked.size)
        assertTrue("refused although it looked valid", access.replace("access-1"))
        assertEquals("refresh-1", asked.last()["refresh_token"])
    }

    @Test fun onlyAClearRefusalEndsTheSignIn() {
        val store = Store(grant(0))
        val access = access(store)
        for (code in listOf(500, 502, 503, 429)) {
            answer = { code to "{}" }
            assertThrows(IOException::class.java) { access.token() }
        }
        assertEquals("kept during an outage", "refresh-0", store.grant?.refreshToken)
        answer = { 400 to """{"error":"invalid_grant"}""" }
        assertNull(access.token())
        assertNull(store.grant)
        assertFalse(access.replace("access-0"))
        assertNull(access.token())
        http.stop(0)
        store.grant = grant(0)
        assertThrows(IOException::class.java) { access.token() }
        assertEquals("refresh-0", store.grant?.refreshToken)
    }

    @Test fun endsTheSignInAtIdentity() {
        client.revoke(grant(0))
        assertEquals(listOf("/realms/family/revoke", "refresh-0", "notify-android"), listOf("path", "token", "client_id").map(asked.single()::get))
    }

    private companion object {
        val key: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()
    }
}
