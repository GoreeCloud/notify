package com.goreecloud.notify.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.signin.Grant
import com.goreecloud.notify.signin.GrantStore
import com.goreecloud.notify.signin.PendingSignIn
import org.json.JSONException
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Which server this phone uses, who it is there, and how the person signed in. */
@SuppressLint("ApplySharedPref") // Written at once: a lost refresh token or a half sign-out cannot be repaired later.
class Session(context: Context, name: String = "session") : GrantStore {
    private val prefs: SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val secret = KeystoreBox("notify-$name")

    val server: ServerAddress? get() = prefs.getString("server", null)?.let { ServerAddress.parse(it) }

    /** A random ID made on this phone. Removing the device on the server retires it for good. */
    val device: UUID? get() = prefs.getString("device", null)?.let(UUID::fromString)
    val deviceName: String get() = prefs.getString("deviceName", null).orEmpty()
    val registered: Boolean get() = prefs.getBoolean("registered", false)
    val paused: Boolean get() = prefs.getBoolean("paused", false)
    val active: Boolean get() = server != null && device != null

    /** Issuer and subject. Stays after a sign-in ended, to recognise the same person coming back. */
    val lastPerson: String? get() = prefs.getString("person", null)

    /** Somebody signed out on this phone, so the next sign-in asks who it is. */
    val leftHere: Boolean get() = prefs.getBoolean("left", false)

    /** The step of the setup guide that the person has reached. [SETUP_DONE] also for everyone who signed in before there was a guide. */
    val setupStep: Int get() = prefs.getInt("setup", SETUP_DONE)

    /** The tips that this person has read, used or refused. */
    val tipsSeen: Set<String> get() = prefs.getStringSet("tips", null).orEmpty().toSet()

    /** For display only. */
    val account: String? get() = prefs.getString("account", null)

    override var grant: Grant?
        get() = open("grant", Grant::of)
        set(value) = keep("grant", value?.toJson())

    var pending: PendingSignIn?
        get() = open("pending", PendingSignIn::of)
        set(value) = keep("pending", value?.toJson())

    fun begin(server: ServerAddress, deviceName: String, grant: Grant) {
        prefs.edit().clear().putString("server", server.url).putString("device", UUID.randomUUID().toString())
            .putString("deviceName", deviceName).putInt("setup", SETUP_AFTER_SIGN_IN).commit()
        resume(grant)
    }

    fun resume(grant: Grant) {
        prefs.edit().putString("person", grant.identity.issuer + " " + grant.subject).putString("account", grant.account)
            .putString("grant", secret.seal(grant.toJson().toString())).commit()
    }

    fun setRegistered() = prefs.edit().putBoolean("registered", true).apply()
    fun setPaused(paused: Boolean) = prefs.edit().putBoolean("paused", paused).apply()
    fun setDeviceName(name: String) = prefs.edit().putString("deviceName", name).apply()

    fun setSetupStep(step: Int) = prefs.edit().putInt("setup", step).apply()
    fun setTipsSeen(tips: Set<String>) = prefs.edit().putStringSet("tips", tips).apply()

    fun end() {
        prefs.edit().clear().putBoolean("left", true).commit()
        secret.forget()
    }

    companion object {
        const val SETUP_DONE = -1

        /** Signing in is the first step of the guide. This is the next one. */
        const val SETUP_AFTER_SIGN_IN = 2
    }

    private fun <T> open(name: String, read: (JSONObject) -> T): T? = try {
        prefs.getString(name, null)?.let(secret::open)?.let { read(JSONObject(it)) }
    } catch (_: JSONException) {
        null
    }

    private fun keep(name: String, value: JSONObject?) {
        prefs.edit().putString(name, value?.let { secret.seal(it.toString()) }).commit()
    }
}

/** Encrypts with a key that Android's keystore holds and never releases. */
private class KeystoreBox(private val alias: String) {
    fun seal(text: String): String {
        val cipher = Cipher.getInstance(MODE).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(text.toByteArray())
        return listOf(cipher.iv, sealed).joinToString(".") { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    /** Null when the key is gone, which means that the person has to sign in again. */
    fun open(text: String): String? = try {
        val (iv, sealed) = text.split('.').map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(MODE).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        String(cipher.doFinal(sealed))
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun forget() = store().deleteEntry(alias)

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    private fun key(): SecretKey = store().getKey(alias, null) as SecretKey?
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
            )
            generateKey()
        }

    private companion object {
        const val MODE = "AES/GCM/NoPadding"
    }
}
