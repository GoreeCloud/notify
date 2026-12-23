package com.goreecloud.notify.signin

import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.net.fetchJson
import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant
import com.nimbusds.oauth2.sdk.OAuth2Error
import com.nimbusds.oauth2.sdk.ParseException
import com.nimbusds.oauth2.sdk.RefreshTokenGrant
import com.nimbusds.oauth2.sdk.ResponseType
import com.nimbusds.oauth2.sdk.Scope
import com.nimbusds.oauth2.sdk.TokenRequest
import com.nimbusds.oauth2.sdk.TokenRevocationRequest
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.Issuer
import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.oauth2.sdk.token.RefreshToken
import com.nimbusds.openid.connect.sdk.AuthenticationRequest
import com.nimbusds.openid.connect.sdk.AuthenticationResponseParser
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.OIDCTokenResponse
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser
import com.nimbusds.openid.connect.sdk.Prompt
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator
import org.json.JSONObject
import java.io.IOException
import java.net.URI

enum class SignInProblem { NotSupported, Cancelled, Expired, Refused }

/** Why signing in did not work. Holds no detail from the server. A lost connection is a plain IOException. */
class SignInException(val problem: SignInProblem) : IOException("Sign-in failed: $problem")

/** One Identity issuer, as its own metadata describes it. */
data class Identity(val issuer: String, val authorize: String, val token: String, val revoke: String, val keys: String) {
    fun toJson(): JSONObject = JSONObject().put("issuer", issuer).put("authorize", authorize).put("token", token).put("revoke", revoke).put("keys", keys)

    companion object {
        fun of(json: JSONObject) = Identity(json.getString("issuer"), json.getString("authorize"), json.getString("token"), json.getString("revoke"), json.getString("keys"))
    }
}

/** A sign-in that is open in the browser. Works once, for ten minutes. */
data class PendingSignIn(val server: String, val deviceName: String, val identity: Identity, val state: String, val nonce: String, val verifier: String, val started: Long) {
    override fun toString() = "PendingSignIn(redacted)"

    fun toJson(): JSONObject = JSONObject().put("server", server).put("deviceName", deviceName).put("identity", identity.toJson())
        .put("state", state).put("nonce", nonce).put("verifier", verifier).put("started", started)

    companion object {
        fun of(json: JSONObject) = PendingSignIn(
            json.getString("server"), json.getString("deviceName"), Identity.of(json.getJSONObject("identity")),
            json.getString("state"), json.getString("nonce"), json.getString("verifier"), json.getLong("started"),
        )
    }
}

/** What Identity gave this phone. The person is issuer plus subject; the account name is only for display. */
data class Grant(val identity: Identity, val subject: String, val account: String?, val accessToken: String, val expires: Long, val refreshToken: String) {
    override fun toString() = "Grant(redacted)"
    fun samePerson(other: Grant) = identity.issuer == other.identity.issuer && subject == other.subject

    fun toJson(): JSONObject = JSONObject().put("identity", identity.toJson()).put("subject", subject).put("account", account)
        .put("accessToken", accessToken).put("expires", expires).put("refreshToken", refreshToken)

    companion object {
        fun of(json: JSONObject) = Grant(
            Identity.of(json.getJSONObject("identity")), json.getString("subject"), if (json.isNull("account")) null else json.getString("account"),
            json.getString("accessToken"), json.getLong("expires"), json.getString("refreshToken"),
        )
    }
}

/**
 * Signs a person in through GoreeCloud Identity with the phone's own browser: OpenID Connect,
 * authorization code and PKCE (RFC 8252). The app never sees the password. Nimbus does the
 * protocol and signature work. Blocking calls; use from a background thread.
 */
class IdentityClient(private val redirect: URI, private val now: () -> Long, private val allowLocalHttp: Boolean = false) {

    /** Asks the Notify server where people sign in, then reads that issuer's own metadata. */
    fun discover(server: ServerAddress): Identity {
        val about = fetchJson(server.wellKnown("oauth-protected-resource")) ?: throw SignInException(SignInProblem.NotSupported)
        val issuers = about.optJSONArray("authorization_servers")
        // The document has to be about the address that the person typed (RFC 9728, section 3.3).
        if (about.optString("resource") != server.url || issuers == null || issuers.length() != 1) throw SignInException(SignInProblem.NotSupported)
        val issuer = issuers.optString(0)
        if (ServerAddress.parse(issuer, allowLocalHttp)?.url != issuer) throw SignInException(SignInProblem.NotSupported)
        val metadata = fetchJson("$issuer/.well-known/openid-configuration") ?: throw SignInException(SignInProblem.NotSupported)
        if (metadata.optString("issuer") != issuer) throw SignInException(SignInProblem.NotSupported)
        // Every address belongs to this issuer, so a code or token cannot be sent to another one.
        fun endpoint(name: String): String = metadata.optString(name).takeIf { it.startsWith("$issuer/") && !it.contains("..") } ?: throw SignInException(SignInProblem.NotSupported)
        return Identity(issuer, endpoint("authorization_endpoint"), endpoint("token_endpoint"), endpoint("revocation_endpoint"), endpoint("jwks_uri"))
    }

    /** The address to open in the browser, and what is needed to finish afterwards. With ask, Identity
     *  shows its form even if the browser is still signed in, so that someone else can take over. */
    fun begin(server: ServerAddress, deviceName: String, identity: Identity, ask: Boolean = false): Pair<URI, PendingSignIn> {
        val state = State()
        val nonce = Nonce()
        val verifier = CodeVerifier()
        val builder = AuthenticationRequest.Builder(ResponseType.CODE, Scope(*SCOPES), CLIENT, redirect).endpointURI(URI(identity.authorize))
            .state(state).nonce(nonce).codeChallenge(verifier, CodeChallengeMethod.S256)
        if (ask) builder.prompt(Prompt(Prompt.Type.LOGIN))
        val request = builder.build()
        return request.toURI() to PendingSignIn(server.url, deviceName, identity, state.value, nonce.value, verifier.value, now())
    }

    /** Finishes with the address that the browser returned. The caller has already forgotten the pending
     *  sign-in, so that one answer works once. */
    fun finish(pending: PendingSignIn, answer: URI): Grant {
        val response = attempt { AuthenticationResponseParser.parse(answer) }
        // Any app can open this address. Only the browser that we sent has the matching state.
        if (response.state == null || response.state != State(pending.state)) throw SignInException(SignInProblem.Expired)
        if (now() - pending.started !in 0..LIFETIME_MS) throw SignInException(SignInProblem.Expired)
        if (response.issuer != null && response.issuer.value != pending.identity.issuer) throw SignInException(SignInProblem.Refused)
        if (!response.indicatesSuccess()) {
            val code = response.toErrorResponse().errorObject?.code
            throw SignInException(if (code == OAuth2Error.ACCESS_DENIED.code) SignInProblem.Cancelled else SignInProblem.Refused)
        }
        val code = response.toSuccessResponse().authorizationCode ?: throw SignInException(SignInProblem.Refused)
        val asked = now()
        val tokens = send(TokenRequest.Builder(URI(pending.identity.token), CLIENT, AuthorizationCodeGrant(code, redirect, CodeVerifier(pending.verifier))).build().toHTTPRequest())
        return attempt {
            val parsed = OIDCTokenResponseParser.parse(tokens)
            if (!parsed.indicatesSuccess()) throw SignInException(SignInProblem.Refused)
            val granted = (parsed.toSuccessResponse() as OIDCTokenResponse).oidcTokens
            val keys = fetchJson(pending.identity.keys) ?: throw SignInException(SignInProblem.Refused)
            val claims = IDTokenValidator(Issuer(pending.identity.issuer), CLIENT, JWSAlgorithm.RS256, JWKSet.parse(keys.toString()))
                .validate(granted.idToken, Nonce(pending.nonce))
            Grant(
                pending.identity, claims.subject.value, claims.getStringClaim("preferred_username")?.take(200),
                granted.accessToken.value, expiry(asked, granted.accessToken.lifetime),
                granted.refreshToken?.value ?: throw SignInException(SignInProblem.Refused),
            )
        }
    }

    /** A fresh access token. Null when Identity has ended this sign-in. */
    fun renew(grant: Grant): Grant? {
        val asked = now()
        val answer = send(TokenRequest.Builder(URI(grant.identity.token), CLIENT, RefreshTokenGrant(RefreshToken(grant.refreshToken))).build().toHTTPRequest())
        // Only a clear refusal ends the sign-in. An outage must not sign anyone out.
        if (answer.statusCode == 400 || answer.statusCode == 401) return null
        if (answer.statusCode != 200) throw IOException("Identity unavailable")
        return attempt {
            val tokens = com.nimbusds.oauth2.sdk.AccessTokenResponse.parse(answer).tokens
            grant.copy(accessToken = tokens.accessToken.value, expires = expiry(asked, tokens.accessToken.lifetime), refreshToken = tokens.refreshToken?.value ?: grant.refreshToken)
        }
    }

    /** Ends this phone's sign-in at Identity (RFC 7009). */
    fun revoke(grant: Grant) {
        val answer = send(TokenRevocationRequest(URI(grant.identity.revoke), CLIENT, RefreshToken(grant.refreshToken)).toHTTPRequest())
        if (answer.statusCode != 200) throw IOException("Identity did not end the sign-in")
    }

    private fun expiry(asked: Long, seconds: Long) = asked + seconds.coerceIn(0, 3600) * 1000

    private fun send(request: HTTPRequest): HTTPResponse {
        request.connectTimeout = 10_000
        request.readTimeout = 15_000
        request.followRedirects = false
        return request.send()
    }

    /** Whatever cannot be read or checked is refused. The library's messages may hold content, so they stop here. */
    private fun <T> attempt(block: () -> T): T = try {
        block()
    } catch (_: ParseException) {
        throw SignInException(SignInProblem.Refused)
    } catch (_: java.text.ParseException) {
        throw SignInException(SignInProblem.Refused)
    } catch (_: BadJOSEException) {
        throw SignInException(SignInProblem.Refused)
    } catch (_: JOSEException) {
        throw SignInException(SignInProblem.Refused)
    } catch (_: IllegalArgumentException) {
        throw SignInException(SignInProblem.Refused)
    }

    companion object {
        /** Public name of this app at every Identity. Not a secret; an installed app cannot keep one. */
        val CLIENT = ClientID("notify-android")
        val SCOPES = arrayOf("openid", "offline_access", "notify.inbox.read", "notify.consents.manage", "notify.devices.use")
        const val LIFETIME_MS = 10 * 60_000L
    }
}
