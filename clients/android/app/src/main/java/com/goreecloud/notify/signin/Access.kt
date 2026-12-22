package com.goreecloud.notify.signin

/** Keeps the grant. Saving returns only once it is stored. */
interface GrantStore {
    var grant: Grant?
}

/**
 * Hands out a valid access token and renews it before it ends. One renewal at a time: Identity
 * accepts each refresh token once, so two at the same moment would end the sign-in.
 */
class Access(private val store: GrantStore, private val renew: (Grant) -> Grant?, private val now: () -> Long) {

    /** Null when the person has to sign in. Throws IOException when Identity cannot be reached. */
    @Synchronized
    fun token(): String? {
        val grant = store.grant ?: return null
        return if (grant.expires - now() > EARLY_MS) grant.accessToken else renewed(grant)?.accessToken
    }

    /** After the server refused a token that still looked valid, for example because of a wrong clock. */
    @Synchronized
    fun replace(refused: String?): Boolean {
        val grant = store.grant ?: return false
        return grant.accessToken != refused || renewed(grant) != null
    }

    private fun renewed(grant: Grant): Grant? = renew(grant).also { store.grant = it }

    companion object {
        const val EARLY_MS = 15_000L
    }
}
